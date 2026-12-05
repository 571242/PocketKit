#!/usr/bin/env python3
"""Publish data-only Clash rules (V1 JSON) and Mihomo Geo binary rule-sets (V2 .srs).

Only fixed upstreams are read; protocol/core releases are observed, never executed.
Both Loyalsoldier/clash-rules and MetaCubeX/meta-rules-dat are GPL-3.0: original snapshots + licenses are served too.
"""
import argparse
import hashlib
import ipaddress
import json
import os
from pathlib import Path
import re
import struct
import subprocess
import tempfile
from datetime import datetime, timezone
import urllib.error
import urllib.parse
import urllib.request
import zlib

BASE_URL = "https://9876-agqvov42zisdyuvnzmi23lrrw4.instabox.tech"
REF_URL = "https://api.github.com/repos/Loyalsoldier/clash-rules/git/ref/heads/release"
LICENSE_URL = "https://raw.githubusercontent.com/Loyalsoldier/clash-rules/master/LICENSE"
META_REF_URL = "https://api.github.com/repos/MetaCubeX/meta-rules-dat/git/ref/heads/sing"
META_LICENSE_URL = "https://raw.githubusercontent.com/MetaCubeX/meta-rules-dat/master/LICENSE"
# 仅同步并发布 private、cn、geolocation-!cn 三个核心主题的 .srs 二进制规则集
META_SRS_SPECS = (
    ("geosite-private", "geosite-private.srs", "geo/geosite/private.srs", 10),
    ("geosite-cn", "geosite-cn.srs", "geo/geosite/cn.srs", 10000),
    ("geosite-geolocation-!cn", "geosite-geolocation-!cn.srs", "geo/geosite/geolocation-!cn.srs", 5000),
    ("geoip-private", "geoip-private.srs", "geo/geoip/private.srs", 5),
    ("geoip-cn", "geoip-cn.srs", "geo/geoip/cn.srs", 500),
)
RELEASES = {
    "flclash": "chen08209/FlClash",
    "mihomo": "MetaCubeX/mihomo",
    "singbox": "SagerNet/sing-box",
}
MAX_BYTES = 12 * 1024 * 1024
MAX_SRS_DECOMPRESSED = 32 * 1024 * 1024
MAX_ENTRIES = 300_000
MAX_LOGICAL_DEPTH = 100
DOMAIN = re.compile(r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)*")
ENTRY = re.compile(r"\s+- ['\"]([^'\"\r\n]+)['\"]\s*")


def now():
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def encoded(value):
    return (json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":")) + "\n").encode()


def atomic(path, body):
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, stage = tempfile.mkstemp(prefix=".tmp-", dir=path.parent)
    try:
        with os.fdopen(fd, "wb") as stream:
            stream.write(body)
            stream.flush()
            os.fsync(stream.fileno())
        os.chmod(stage, 0o644)
        os.replace(stage, path)
    finally:
        if os.path.exists(stage):
            os.unlink(stage)


def read_json(path, default):
    try:
        return json.loads(Path(path).read_bytes())
    except (OSError, ValueError):
        return default


def trusted_url(url):
    parsed = urllib.parse.urlsplit(url)
    return (parsed.scheme == "https" and parsed.hostname in ("api.github.com", "raw.githubusercontent.com")
            and parsed.port in (None, 443) and not parsed.username and not parsed.password)


class SafeRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        if not trusted_url(newurl):
            raise ValueError("untrusted upstream redirect")
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def fetch(url, cache):
    if not trusted_url(url):
        raise ValueError("untrusted source")
    # 固定 commit URL 映射为按文件名的共享缓存槽位，避免每日 commit 导致缓存膨胀
    cache_url = re.sub(
        r"(/(?:Loyalsoldier/clash-rules|MetaCubeX/meta-rules-dat)/)[0-9a-f]{40}/",
        r"\1snapshot/",
        url,
    )
    key = hashlib.sha256(cache_url.encode()).hexdigest()
    body_path, meta_path = cache / (key + ".body"), cache / (key + ".json")
    old = read_json(meta_path, {})
    headers = {"User-Agent": "PocketKit-rule-sync/2",
               "Accept": "application/vnd.github+json" if "api.github.com" in url else "*/*"}
    cached = body_path.read_bytes() if body_path.is_file() else None
    if cached is not None and hashlib.sha256(cached).hexdigest() == old.get("sha256") and old.get("etag"):
        headers["If-None-Match"] = old["etag"]
    opener = urllib.request.build_opener(SafeRedirect())
    try:
        with opener.open(urllib.request.Request(url, headers=headers), timeout=40) as response:
            if response.status != 200:
                raise ValueError("unexpected upstream status")
            data = response.read(MAX_BYTES + 1)
            if not data or len(data) > MAX_BYTES:
                raise ValueError("upstream size limit")
            etag = response.headers.get("ETag", "")
    except urllib.error.HTTPError as error:
        if error.code != 304 or "If-None-Match" not in headers:
            raise
        return cached
    atomic(body_path, data)
    atomic(meta_path, encoded({"etag": etag, "sha256": hashlib.sha256(data).hexdigest()}))
    return data


def payload(data):
    text = data.decode("utf-8-sig")
    lines = text.splitlines()
    if not lines or lines[0].strip() != "payload:":
        raise ValueError("not a Clash payload")
    values = []
    for line in lines[1:]:
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        match = ENTRY.fullmatch(line)
        if not match:
            raise ValueError("unsupported payload syntax")
        values.append(match[1])
        if len(values) > MAX_ENTRIES:
            raise ValueError("entry limit")
    if not values:
        raise ValueError("empty payload")
    return values


def domains(data):
    exact, suffix = set(), set()
    for value in payload(data):
        is_suffix = value.startswith("+.")
        domain = value[2:] if is_suffix else value
        if len(domain) > 253 or not DOMAIN.fullmatch(domain):
            raise ValueError("invalid domain")
        (suffix if is_suffix else exact).add(domain)
    return {"domain": sorted(exact), "domain_suffix": sorted(suffix)}


def cidrs(data):
    values = set()
    for value in payload(data):
        network = ipaddress.ip_network(value, strict=True)
        if network.prefixlen < (8 if network.version == 4 else 16):
            raise ValueError("overbroad network")
        values.add(str(network))
    return sorted(values)


def make_bundle(raw):
    direct, proxy = domains(raw["direct"]), domains(raw["proxy"])
    direct["ip_cidr"] = cidrs(raw["cncidr"])
    counts = {"directDomains": len(direct["domain"]) + len(direct["domain_suffix"]),
              "proxyDomains": len(proxy["domain"]) + len(proxy["domain_suffix"]), "cnCidrs": len(direct["ip_cidr"])}
    if counts["directDomains"] < 500 or counts["proxyDomains"] < 500 or counts["cnCidrs"] < 100:
        raise ValueError("implausibly small upstream")
    if sum(counts.values()) > MAX_ENTRIES:
        raise ValueError("combined entry limit")
    body = encoded({"schemaVersion": 1, "rules": {"direct": direct, "proxy": proxy}})
    if len(body) > MAX_BYTES:
        raise ValueError("bundle size limit")
    return body, counts


# ---------------------------------------------------------------- V2 .srs 二进制解析与校验


def _read_uvarint(buf, pos):
    val = 0
    shift = 0
    while True:
        if pos >= len(buf):
            raise ValueError("truncated uvarint")
        b = buf[pos]
        pos += 1
        if b < 0x80:
            return val | (b << shift), pos
        val |= (b & 0x7F) << shift
        shift += 7
        if shift > 63:
            raise ValueError("uvarint overflow")


def _read_bytes_slice(buf, pos):
    n, pos = _read_uvarint(buf, pos)
    if n < 0 or pos + n > len(buf):
        raise ValueError("truncated bytes slice")
    return buf[pos:pos + n], pos + n


def _read_uint64_slice(buf, pos):
    n, pos = _read_uvarint(buf, pos)
    byte_len = n * 8
    if n < 0 or pos + byte_len > len(buf):
        raise ValueError("truncated uint64 slice")
    vals = list(struct.unpack(f">{n}Q", buf[pos:pos + byte_len])) if n else []
    return vals, pos + byte_len


def _read_string_list(buf, pos):
    n, pos = _read_uvarint(buf, pos)
    items = []
    for _ in range(n):
        raw, pos = _read_bytes_slice(buf, pos)
        items.append(raw.decode("utf-8"))
    return items, pos


def _count_succinct_domains(buf, pos):
    """解析并校验 sing/common/domain.succinctSet，按 Dump 口径统计 domain+domain_suffix 条目数。"""
    if pos >= len(buf):
        raise ValueError("truncated domain matcher")
    pos += 1  # 版本字节
    leaves, pos = _read_uint64_slice(buf, pos)
    label_bitmap, pos = _read_uint64_slice(buf, pos)
    labels, pos = _read_bytes_slice(buf, pos)

    ones_count = 0
    last_one_index = -1
    for word_idx, word in enumerate(label_bitmap):
        ones_count += word.bit_count()
        if word != 0:
            last_one_index = (word_idx << 6) | (word.bit_length() - 1)
    zeros_count = last_one_index + 1 - ones_count
    if ones_count != zeros_count + 1 or len(labels) != zeros_count:
        raise ValueError("malformed succinct set")

    leaves_words = (ones_count + 63) >> 6
    if len(leaves) < leaves_words:
        leaves = leaves + [0] * (leaves_words - len(leaves))

    ranks = []
    total_ones = 0
    for w in label_bitmap:
        ranks.append(total_ones)
        total_ones += w.bit_count()
    ranks.append(total_ones)

    selects = []
    ith = -1
    for i in range(len(label_bitmap) << 6):
        if (label_bitmap[i >> 6] >> (i & 63)) & 1:
            ith += 1
            if (ith & 31) == 0:
                selects.append(i)

    def get_bit(bm, idx):
        wi = idx >> 6
        return (bm[wi] >> (idx & 63)) & 1 if wi < len(bm) else 0

    keys = []
    cur = bytearray()
    if get_bit(leaves, 0):
        keys.append("")
    stack = [[0, 0]]
    while stack:
        top = stack[-1]
        if get_bit(label_bitmap, top[1]):
            stack.pop()
            if stack:
                cur.pop()
                stack[-1][1] += 1
            continue
        cur.append(labels[top[1] - top[0]])
        idx1 = top[1] + 1
        wi = idx1 >> 6
        c1 = ranks[wi] + (label_bitmap[wi] & ((1 << (idx1 & 63)) - 1)).bit_count()
        next_node = idx1 - c1
        target_one = next_node - 1
        swi = selects[target_one >> 5] >> 6
        while ranks[swi + 1] <= target_one:
            swi += 1
        rem = target_one - ranks[swi]
        w = label_bitmap[swi]
        for _ in range(rem):
            w &= w - 1
        next_bm = (swi << 6) + (w & -w).bit_length()
        if get_bit(leaves, next_node):
            keys.append(cur.decode("utf-8"))
        stack.append([next_node, next_bm])

    domain_set = set()
    prefix_set = set()
    prefix_count = 0
    for k in keys:
        rk = k[::-1]
        if rk.startswith("\r"):
            prefix_set.add(rk[1:])
        elif rk.startswith("\n"):
            prefix_count += 1
        else:
            domain_set.add(rk)
    for p in prefix_set:
        if p.startswith(".") and p[1:] in domain_set:
            domain_set.remove(p[1:])
        prefix_count += 1
    return len(domain_set) + prefix_count, pos


def _count_ip_set(buf, pos):
    if pos + 9 > len(buf):
        raise ValueError("truncated ip set")
    ver = buf[pos]
    pos += 1
    if ver != 1:
        raise ValueError("unsupported ip set version")
    cnt = struct.unpack(">Q", buf[pos:pos + 8])[0]
    pos += 8
    for _ in range(cnt):
        for _ in range(2):
            alen, pos = _read_uvarint(buf, pos)
            if alen not in (4, 16) or pos + alen > len(buf):
                raise ValueError("invalid ip range address")
            pos += alen
    return cnt, pos


def _skip_prefix(buf, pos):
    if pos >= len(buf):
        raise ValueError("truncated prefix")
    alen = buf[pos]
    pos += 1
    if alen not in (4, 16) or pos + alen + 1 > len(buf):
        raise ValueError("invalid prefix")
    return pos + alen + 1


def _parse_srs_rule(buf, pos, depth):
    if depth > MAX_LOGICAL_DEPTH or pos >= len(buf):
        raise ValueError("invalid rule depth or eof")
    rtype = buf[pos]
    pos += 1
    if rtype == 1:
        if pos >= len(buf) or buf[pos] not in (0, 1):
            raise ValueError("unknown logical rule mode")
        pos += 1
        cnt, pos = _read_uvarint(buf, pos)
        entries = 0
        for _ in range(cnt):
            sub_entries, pos = _parse_srs_rule(buf, pos, depth + 1)
            entries += sub_entries
        if pos >= len(buf):
            raise ValueError("truncated logical invert")
        return entries, pos + 1
    if rtype != 0:
        raise ValueError("unknown rule type")

    entries = 0
    while True:
        if pos >= len(buf):
            raise ValueError("truncated rule item")
        itype = buf[pos]
        pos += 1
        if itype == 0xFF:
            if pos >= len(buf):
                raise ValueError("truncated invert flag")
            return entries, pos + 1
        if itype == 2:
            cnt, pos = _count_succinct_domains(buf, pos)
            entries += cnt
        elif itype in (3, 4):
            strs, pos = _read_string_list(buf, pos)
            if any(not s or len(s) > 4096 for s in strs):
                raise ValueError("invalid string pattern in srs")
            entries += len(strs)
        elif itype in (1, 8, 10, 11, 12, 13, 14, 15, 17, 23):
            strs, pos = _read_string_list(buf, pos)
            entries += len(strs)
        elif itype in (5, 6):
            cnt, pos = _count_ip_set(buf, pos)
            entries += cnt
        elif itype in (0, 7, 9):
            cnt, pos = _read_uvarint(buf, pos)
            if pos + cnt * 2 > len(buf):
                raise ValueError("truncated uint16 list")
            pos += cnt * 2
            entries += cnt
        elif itype == 18:
            cnt, pos = _read_uvarint(buf, pos)
            if pos + cnt > len(buf):
                raise ValueError("truncated uint8 list")
            pos += cnt
            entries += cnt
        elif itype in (19, 20):
            entries += 1
        elif itype == 21:
            size, pos = _read_uvarint(buf, pos)
            for _ in range(size):
                if pos >= len(buf):
                    raise ValueError("truncated interface key")
                pos += 1
                pcnt, pos = _read_uvarint(buf, pos)
                for _ in range(pcnt):
                    pos = _skip_prefix(buf, pos)
                    entries += 1
        elif itype == 22:
            pcnt, pos = _read_uvarint(buf, pos)
            for _ in range(pcnt):
                pos = _skip_prefix(buf, pos)
                entries += 1
        elif itype == 16:
            # AdGuardDomainMatcher 使用与 succinctSet 相同的位图+切片布局
            cnt, pos = _count_succinct_domains(buf, pos)
            entries += cnt
        else:
            raise ValueError(f"unsupported srs rule item type: {itype}")


def inspect_srs(data):
    """校验 sing-box .srs 二进制格式合法性并统计精确条目数（与 SrsRuleSet.java 一致）。"""
    if not isinstance(data, (bytes, bytearray)) or len(data) < 5 or data[:3] != b"SRS":
        raise ValueError("invalid SRS magic")
    version = data[3]
    if version < 1 or version > 5:
        raise ValueError(f"unsupported SRS version: {version}")
    try:
        dec = zlib.decompressobj()
        raw = dec.decompress(data[4:], MAX_SRS_DECOMPRESSED + 1)
        if len(raw) > MAX_SRS_DECOMPRESSED or not dec.eof or dec.unused_data:
            raise ValueError("invalid or oversized zlib payload")
        raw += dec.flush()
        pos = 0
        rule_cnt, pos = _read_uvarint(raw, pos)
        entries = 0
        for _ in range(rule_cnt):
            cnt, pos = _parse_srs_rule(raw, pos, 0)
            entries += cnt
        if pos != len(raw):
            raise ValueError("trailing bytes in SRS payload")
        return {"version": version, "rules": rule_cnt, "entries": entries}
    except (zlib.error, UnicodeDecodeError, struct.error) as error:
        raise ValueError(f"corrupt SRS payload: {error}") from error


# ---------------------------------------------------------------- 上游版本观测与同步


def watch_releases(cache, previous, get=fetch):
    observed, errors = dict(previous), {}
    for name, repo in RELEASES.items():
        try:
            release = json.loads(get("https://api.github.com/repos/" + repo + "/releases/latest", cache))
            tag = release["tag_name"]
            if not isinstance(tag, str) or not 0 < len(tag) < 100 or release.get("draft") or release.get("prerelease"):
                raise ValueError("invalid release")
            item = {"tag": tag, "url": "https://github.com/" + repo + "/releases/tag/" + urllib.parse.quote(tag, safe=""),
                    "publishedAt": release.get("published_at"), "requiresAppUpgrade": True, "autoInstall": False}
            old = previous.get(name, {})
            item["detectedAt"] = old.get("detectedAt", now()) if old.get("tag") == tag else now()
            # Notes are evidence for a future APK upgrade, never executable configuration.
            item["notes"] = str(release.get("body") or "")[:4000]
            observed[name] = item
        except Exception as error:
            errors[name] = type(error).__name__
    return observed, errors


def _sync_v1_core(root, cache, get, validator, releases, errors, previous_state):
    manifest_path = root / "rules-manifest.json"
    state = {"lastAttemptAt": now(), "lastSuccessAt": previous_state.get("lastSuccessAt"),
             "upstreamReleases": releases, "upstreamErrors": errors, "lastError": None}
    try:
        commit = json.loads(get(REF_URL, cache))["object"]["sha"]
        if not isinstance(commit, str) or not re.fullmatch("[0-9a-f]{40}", commit):
            raise ValueError("invalid source commit")
        raw, sources = {}, []
        for name in ("direct", "proxy", "cncidr"):
            url = "https://raw.githubusercontent.com/Loyalsoldier/clash-rules/" + commit + "/" + name + ".txt"
            raw[name] = get(url, cache)
            digest = hashlib.sha256(raw[name]).hexdigest()
            sources.append({"name": name, "url": url, "sha256": digest, "license": "GPL-3.0",
                            "sourceUrl": BASE_URL + "/rule-sources/" + digest + ".txt"})
        body, counts = make_bundle(raw)
        if validator:
            validator(body)
        digest = hashlib.sha256(body).hexdigest()
        license_data = get(LICENSE_URL, cache)
        if b"GNU GENERAL PUBLIC LICENSE" not in license_data or b"Version 3" not in license_data:
            raise ValueError("missing upstream license")
        for item, name in zip(sources, ("direct", "proxy", "cncidr")):
            atomic(root / "rule-sources" / (item["sha256"] + ".txt"), raw[name])
        atomic(root / "rule-sources" / "LICENSE.txt", license_data)
        atomic(root / "rules" / (digest + ".json"), body)
        old = read_json(manifest_path, {})
        manifest = {"rulesSchemaVersion": 1, "rulesVersion": digest, "rulesSha256": digest,
                    "rulesBytes": len(body), "rulesUrl": BASE_URL + "/rules/" + digest + ".json",
                    "rulesUpdatedAt": old.get("rulesUpdatedAt", now()) if old.get("rulesVersion") == digest else now(),
                    "rulesCounts": counts, "rulesSourceCommit": commit, "rulesSources": sources,
                    "rulesLicenseUrl": BASE_URL + "/rule-sources/LICENSE.txt", "rulesMinAppCode": 22}
        atomic(manifest_path, encoded(manifest))
        state.update({"lastSuccessAt": now(), "active": manifest, "changed": old.get("rulesVersion") != digest})
    except Exception as error:
        state.update({"lastError": type(error).__name__ + ": " + str(error)[:180],
                      "active": read_json(manifest_path, {}), "changed": False})
    return state


def _sync_v2_core(root, cache, get, validator, previous_v2_state):
    manifest_path = root / "rules-v2-manifest.json"
    v2_state = {"lastAttemptAt": now(), "lastSuccessAt": previous_v2_state.get("lastSuccessAt"), "lastError": None}
    try:
        commit = json.loads(get(META_REF_URL, cache))["object"]["sha"]
        if not isinstance(commit, str) or not re.fullmatch("[0-9a-f]{40}", commit):
            raise ValueError("invalid v2 source commit")
        raw_files = {}
        files_meta = []
        total_bytes = 0
        total_entries = 0
        for tag, fname, rel_path, min_entries in META_SRS_SPECS:
            url = f"https://raw.githubusercontent.com/MetaCubeX/meta-rules-dat/{commit}/{rel_path}"
            data = get(url, cache)
            info = inspect_srs(data)
            if info["entries"] < min_entries:
                raise ValueError(f"implausibly small {fname}: {info['entries']} < {min_entries}")
            digest = hashlib.sha256(data).hexdigest()
            raw_files[fname] = (digest, data)
            total_bytes += len(data)
            total_entries += info["entries"]
            files_meta.append({
                "tag": tag,
                "file": fname,
                "sha256": digest,
                "bytes": len(data),
                "entries": info["entries"],
                "url": f"{BASE_URL}/rules-srs/{digest}.srs",
            })
        if total_entries > MAX_ENTRIES:
            raise ValueError("v2 combined entry limit")
        if validator:
            validator(raw_files)
        license_data = get(META_LICENSE_URL, cache)
        if b"GNU GENERAL PUBLIC LICENSE" not in license_data or b"Version 3" not in license_data:
            raise ValueError("missing v2 upstream license")
        for _, (digest, data) in raw_files.items():
            atomic(root / "rules-srs" / (digest + ".srs"), data)
        atomic(root / "rule-sources" / "META-RULES-DAT-LICENSE.txt", license_data)
        version_digest = hashlib.sha256(encoded(files_meta)).hexdigest()
        old = read_json(manifest_path, {})
        changed = old.get("rulesV2Version") != version_digest
        if changed:
            manifest_v2 = {
                "rulesV2SchemaVersion": 2,
                "rulesV2Version": version_digest,
                "rulesV2Sha256": version_digest,
                "rulesV2TotalBytes": total_bytes,
                "rulesV2Bytes": total_bytes,
                "rulesV2TotalEntries": total_entries,
                "rulesV2UpdatedAt": now(),
                "rulesV2Source": "MetaCubeX/meta-rules-dat",
                "rulesV2SourceCommit": commit,
                "rulesV2LicenseUrl": BASE_URL + "/rule-sources/META-RULES-DAT-LICENSE.txt",
                "rulesV2MinAppCode": 41,
                "rulesV2Files": files_meta,
            }
            atomic(manifest_path, encoded(manifest_v2))
        else:
            manifest_v2 = old
        v2_state.update({"lastSuccessAt": now(), "lastObservedCommit": commit,
                         "active": manifest_v2, "changed": changed})
    except Exception as error:
        v2_state.update({"lastError": type(error).__name__ + ": " + str(error)[:180],
                         "active": read_json(manifest_path, {}), "changed": False})
    return v2_state


def sync(root, get=fetch, validator=None, validator_v2=None, include_v2=False):
    """兼容原有 V1 测试签名；默认仅在显式启用 include_v2 时同步 V2。"""
    root = Path(root)
    cache = root / "rule-cache"
    cache.mkdir(parents=True, exist_ok=True)
    state_path = root / "rules-state.json"
    previous = read_json(state_path, {})
    releases, errors = watch_releases(cache, previous.get("upstreamReleases", {}), get)
    state = _sync_v1_core(root, cache, get, validator, releases, errors, previous)
    if include_v2:
        v2_state = _sync_v2_core(root, cache, get, validator_v2, previous.get("v2", {}))
        state["v2"] = v2_state
        ok = state["lastError"] is None and v2_state["lastError"] is None
    else:
        if "v2" in previous:
            state["v2"] = previous["v2"]
        ok = state["lastError"] is None
    atomic(state_path, encoded(state))
    summary = {"ok": ok, "changed": state["changed"],
               "rulesVersion": state["active"].get("rulesVersion"), "counts": state["active"].get("rulesCounts"),
               "upstreamTags": {k: v["tag"] for k, v in releases.items()},
               "upstreamErrors": errors, "error": state["lastError"]}
    if include_v2:
        summary.update({
            "v2Changed": state["v2"]["changed"],
            "rulesV2Version": state["v2"]["active"].get("rulesV2Version"),
            "v2TotalEntries": state["v2"]["active"].get("rulesV2TotalEntries"),
            "v2Error": state["v2"]["lastError"],
        })
    print(json.dumps(summary))
    return 0 if ok else 1


def sync_v2(root, get=fetch, validator=None):
    """独立同步 V2 二进制 .srs 规则集（保留 rules-state.json 其余字段）。"""
    root = Path(root)
    cache = root / "rule-cache"
    cache.mkdir(parents=True, exist_ok=True)
    state_path = root / "rules-state.json"
    previous = read_json(state_path, {})
    v2_state = _sync_v2_core(root, cache, get, validator, previous.get("v2", {}))
    previous["v2"] = v2_state
    atomic(state_path, encoded(previous))
    print(json.dumps({"ok": v2_state["lastError"] is None, "changed": v2_state["changed"],
                      "rulesV2Version": v2_state["active"].get("rulesV2Version"),
                      "totalEntries": v2_state["active"].get("rulesV2TotalEntries"),
                      "error": v2_state["lastError"]}))
    return 0 if v2_state["lastError"] is None else 1


def cli_validator(command, root):
    def validate(body):
        bundle = json.loads(body)["rules"]
        direct, proxy = bundle["direct"], bundle["proxy"]
        rules = []
        for field, group, outbound in (("domain", proxy, "proxy"), ("domain", direct, "direct"),
                                        ("domain_suffix", proxy, "proxy"), ("domain_suffix", direct, "direct"),
                                        ("ip_cidr", direct, "direct")):
            if group.get(field):
                rules.append({field: group[field], "action": "route", "outbound": outbound})
        config = {"outbounds": [{"type": "direct", "tag": "direct"}, {"type": "direct", "tag": "proxy"}],
                  "route": {"rules": rules, "final": "proxy"}}
        path = root / "rule-cache" / "native-check.json"
        atomic(path, encoded(config))
        result = subprocess.run([command, "check", "-c", str(path)], capture_output=True, timeout=45)
        if result.returncode:
            raise ValueError("sing-box native validation failed")
    return validate


def cli_validator_v2(command, root):
    """使用 sing-box 1.14.3 真实检查 5 个 .srs 规则集与 DNS/Route 语法。"""
    def validate(raw_files):
        check_dir = root / "rule-cache" / "v2-check"
        check_dir.mkdir(parents=True, exist_ok=True)
        rule_sets = []
        for tag, fname, _, _ in META_SRS_SPECS:
            _, data = raw_files[fname]
            srs_path = check_dir / fname
            atomic(srs_path, data)
            rule_sets.append({"type": "local", "tag": tag, "format": "binary", "path": str(srs_path)})
        config = {
            "dns": {
                "servers": [
                    {"type": "https", "tag": "proxy-dns", "server": "1.1.1.1", "detour": "proxy"},
                    {"type": "udp", "tag": "direct-dns", "server": "223.5.5.5"},
                ],
                "rules": [
                    {"rule_set": ["geosite-private", "geosite-cn"], "action": "route", "server": "direct-dns"},
                    {"rule_set": ["geosite-geolocation-!cn"], "action": "route", "server": "proxy-dns"},
                ],
                "final": "proxy-dns",
                "strategy": "ipv4_only",
            },
            "outbounds": [{"type": "direct", "tag": "direct"}, {"type": "direct", "tag": "proxy"}],
            "route": {
                "rule_set": rule_sets,
                "rules": [
                    {"ip_is_private": True, "action": "route", "outbound": "direct"},
                    {"rule_set": ["geosite-private", "geoip-private"], "action": "route", "outbound": "direct"},
                    {"rule_set": ["geosite-cn"], "action": "route", "outbound": "direct"},
                    {"rule_set": ["geosite-geolocation-!cn"], "action": "route", "outbound": "proxy"},
                    {"action": "resolve", "server": "direct-dns", "strategy": "ipv4_only"},
                    {"rule_set": ["geoip-cn"], "action": "route", "outbound": "direct"},
                ],
                "final": "proxy",
                "default_domain_resolver": "direct-dns",
            },
        }
        path = check_dir / "native-check-v2.json"
        atomic(path, encoded(config))
        result = subprocess.run([command, "check", "-c", str(path)], capture_output=True, timeout=45)
        if result.returncode:
            raise ValueError("sing-box v2 native validation failed")
    return validate


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--data-dir", default="/data/pocketkit-hub")
    parser.add_argument("--validator", help="pinned sing-box 1.14.3 executable; supplied by deployment")
    parser.add_argument("--mode", choices=("both", "v1", "v2"), default="both",
                        help="sync target: both (default dual-track), v1 only, or v2 only")
    args = parser.parse_args()
    root = Path(args.data_dir)
    val_v1 = cli_validator(args.validator, root) if args.validator else None
    val_v2 = cli_validator_v2(args.validator, root) if args.validator else None
    if args.mode == "v2":
        raise SystemExit(sync_v2(root, validator=val_v2))
    raise SystemExit(sync(root, validator=val_v1, validator_v2=val_v2, include_v2=(args.mode == "both")))
