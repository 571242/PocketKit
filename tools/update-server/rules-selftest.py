"""Offline self-checks for V1/V2 rule conversion, immutable publication and failure rollback."""
import contextlib
import hashlib
import importlib.util
import io
import json
from pathlib import Path
import tempfile
import unittest

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
SCRATCH = ROOT / ".scratch" / "proxy-rules-094-tests"
SCRATCH.mkdir(parents=True, exist_ok=True)
spec = importlib.util.spec_from_file_location("rule_sync", HERE / "rules-sync.py")
sync = importlib.util.module_from_spec(spec)
spec.loader.exec_module(sync)


def payload(values):
    return ("payload:\n" + "".join("  - '" + value + "'\n" for value in values)).encode()


def fixture():
    return {"direct": payload(["+.cn", "apple-cdn.example.com"] + ["+.cn%d.example.com" % i for i in range(600)]),
            "proxy": payload(["scholar.google.cn", "+.apple.com"] + ["+.p%d.example.com" % i for i in range(600)]),
            "cncidr": payload(["10.%d.0.0/16" % i for i in range(128)])}


def bundled_srs_bytes():
    rules_dir = ROOT / "app" / "src" / "main" / "assets" / "rules"
    manifest = json.loads((rules_dir / "manifest.json").read_bytes())
    data = {item["file"]: (rules_dir / item["file"]).read_bytes() for item in manifest["files"]}
    return manifest, data


class RuleTest(unittest.TestCase):
    def test_domain_semantics_and_deterministic_json(self):
        raw = fixture()
        body, counts = sync.make_bundle(raw)
        parsed = json.loads(body)
        self.assertEqual(parsed["schemaVersion"], 1)
        self.assertIn("cn", parsed["rules"]["direct"]["domain_suffix"])
        self.assertIn("apple-cdn.example.com", parsed["rules"]["direct"]["domain"])
        self.assertIn("scholar.google.cn", parsed["rules"]["proxy"]["domain"])
        self.assertEqual(body, sync.make_bundle(raw)[0])
        self.assertEqual(sum(counts.values()), 1332)

    def test_empty_html_unknown_syntax_and_invalid_domains_rejected(self):
        for bad in (b"<html>error</html>", b"payload:\n", b"payload:\n  - !include /etc/passwd\n",
                    payload(["+.com;touch /tmp/x"]), payload(["*.example.com"]), payload(["-bad.example"])):
            with self.assertRaises(ValueError, msg=repr(bad)):
                sync.domains(bad)

    def test_cidr_validation(self):
        for bad in ("0.0.0.0/0", "::/0", "1.2.3.4/8", "host.example/24", "8.8.8.8/33"):
            with self.assertRaises(ValueError, msg=bad):
                sync.cidrs(payload([bad]))
        self.assertEqual(sync.cidrs(payload(["1.0.1.0/24", "2400:3200::/32"])), ["1.0.1.0/24", "2400:3200::/32"])

    def test_small_partial_dataset_rejected(self):
        raw = fixture()
        raw["proxy"] = payload(["+.example.com"])
        with self.assertRaises(ValueError):
            sync.make_bundle(raw)

    def test_trust_boundaries(self):
        self.assertTrue(sync.trusted_url(sync.REF_URL))
        self.assertTrue(sync.trusted_url(sync.META_REF_URL))
        for url in ("http://api.github.com/x", "https://evil.test/x", "https://api.github.com.evil.test/x",
                    "https://user:password@api.github.com/x", "https://api.github.com:444/x"):
            self.assertFalse(sync.trusted_url(url), url)

    def test_conditional_fetch_and_corrupt_cache(self):
        from unittest.mock import patch
        import urllib.error

        class Response(io.BytesIO):
            status = 200
            headers = {"ETag": '"snapshot"'}

        requests = []

        class Opener:
            def open(self, request, timeout):
                requests.append(request)
                if len(requests) == 1:
                    return Response(b"safe cached payload")
                raise urllib.error.HTTPError(request.full_url, 304, "unchanged", {}, None)

        with tempfile.TemporaryDirectory(dir=SCRATCH) as directory, patch.object(sync.urllib.request, "build_opener", return_value=Opener()):
            cache = Path(directory)
            first = sync.fetch(sync.REF_URL, cache)
            self.assertEqual(sync.fetch(sync.REF_URL, cache), first)
            self.assertEqual(requests[-1].get_header("If-none-match"), '"snapshot"')
            next(cache.glob("*.body")).write_bytes(b"corrupt")
            with self.assertRaises(urllib.error.HTTPError):
                sync.fetch(sync.REF_URL, cache)
            self.assertIsNone(requests[-1].get_header("If-none-match"))

    def test_publish_hash_sources_unchanged_and_rollback(self):
        raw = fixture()
        bad = {"enabled": False}
        urls = []

        def get(url, cache):
            urls.append(url)
            if url == sync.REF_URL:
                return sync.encoded({"object": {"sha": "a" * 40}})
            if url == sync.LICENSE_URL:
                return b"GNU GENERAL PUBLIC LICENSE\nVersion 3\n"
            if "/releases/latest" in url:
                return sync.encoded({"tag_name": "v1.0", "published_at": "2026-10-24T00:00:00Z", "body": "test notes"})
            name = url.rsplit("/", 1)[1].split(".")[0]
            return b"not rules" if bad["enabled"] and name == "proxy" else raw[name]

        with tempfile.TemporaryDirectory(dir=SCRATCH) as directory, contextlib.redirect_stdout(io.StringIO()):
            root = Path(directory)
            self.assertEqual(sync.sync(root, get), 0)
            before = (root / "rules-manifest.json").read_bytes()
            manifest = json.loads(before)
            body = (root / "rules" / (manifest["rulesVersion"] + ".json")).read_bytes()
            self.assertEqual(hashlib.sha256(body).hexdigest(), manifest["rulesSha256"])
            self.assertEqual(len(body), manifest["rulesBytes"])
            for source in manifest["rulesSources"]:
                original = (root / "rule-sources" / (source["sha256"] + ".txt")).read_bytes()
                self.assertEqual(hashlib.sha256(original).hexdigest(), source["sha256"])
                self.assertIn("/" + "a" * 40 + "/", source["url"])
            self.assertEqual(sync.sync(root, get), 0)
            self.assertEqual(before, (root / "rules-manifest.json").read_bytes())
            self.assertFalse(sync.read_json(root / "rules-state.json", {})["changed"])
            bad["enabled"] = True
            self.assertEqual(sync.sync(root, get), 1)
            self.assertEqual(before, (root / "rules-manifest.json").read_bytes())
            self.assertEqual(body, (root / "rules" / (manifest["rulesVersion"] + ".json")).read_bytes())
            state = sync.read_json(root / "rules-state.json", {})
            self.assertTrue(state["lastError"])
            self.assertEqual(state["active"]["rulesVersion"], manifest["rulesVersion"])

    def test_native_failure_keeps_previous_manifest(self):
        raw = fixture()

        def get(url, cache):
            if url == sync.REF_URL:
                return sync.encoded({"object": {"sha": "a" * 40}})
            if url == sync.LICENSE_URL:
                return b"GNU GENERAL PUBLIC LICENSE\nVersion 3\n"
            if "/releases/latest" in url:
                raise OSError("offline")
            return raw[url.rsplit("/", 1)[1].split(".")[0]]

        def reject(body):
            raise ValueError("native check rejected")

        with tempfile.TemporaryDirectory(dir=SCRATCH) as directory, contextlib.redirect_stdout(io.StringIO()):
            root = Path(directory)
            self.assertEqual(sync.sync(root, get), 0)
            before = (root / "rules-manifest.json").read_bytes()
            self.assertEqual(sync.sync(root, get, reject), 1)
            self.assertEqual(before, (root / "rules-manifest.json").read_bytes())
            self.assertEqual(sync.read_json(root / "rules-state.json", {})["upstreamErrors"],
                             {"flclash": "OSError", "mihomo": "OSError", "singbox": "OSError"})

    # --- V2 .srs 二进制校验与双轨同步测试 ---

    def test_inspect_srs_matches_bundled_assets(self):
        manifest, files = bundled_srs_bytes()
        self.assertEqual(len(manifest["files"]), 5)
        total = 0
        for item in manifest["files"]:
            info = sync.inspect_srs(files[item["file"]])
            self.assertGreaterEqual(info["version"], 1)
            self.assertEqual(info["entries"], item["entries"], item["file"])
            total += info["entries"]
        self.assertEqual(total, manifest["totalEntries"])

    def test_inspect_srs_rejects_corrupt_payloads(self):
        import zlib
        valid = b"SRS\x02" + zlib.compress(b"\x01\x00\x03\x01\x03foo\xff\x00")
        self.assertEqual(sync.inspect_srs(valid)["entries"], 1)
        for bad in (
            b"",
            b"MRS\x02" + valid[4:],
            b"SRS\x09" + valid[4:],
            b"SRS\x02not-zlib",
            b"SRS\x02" + zlib.compress(b"\x01\x00\xff\x00") + b"extra",
            b"SRS\x02" + zlib.compress(b"\x01\x02\xff\x00"),
            b"SRS\x02" + zlib.compress(b"\x01\x00\xfe\xff\x00"),
        ):
            with self.assertRaises(ValueError, msg=repr(bad[:16])):
                sync.inspect_srs(bad)

    def test_v2_dual_track_sync_and_rollback(self):
        import zlib
        raw_v1 = fixture()
        manifest_assets, srs_data = bundled_srs_bytes()
        bad_v2 = {"enabled": False}
        reject_v2 = {"enabled": False}
        commit_v2 = {"sha": "c" * 40}

        def get(url, cache):
            if url == sync.REF_URL:
                return sync.encoded({"object": {"sha": "a" * 40}})
            if url == sync.META_REF_URL:
                return sync.encoded({"object": {"sha": commit_v2["sha"]}})
            if url in (sync.LICENSE_URL, sync.META_LICENSE_URL):
                return b"GNU GENERAL PUBLIC LICENSE\nVersion 3\n"
            if "/releases/latest" in url:
                return sync.encoded({"tag_name": "v1.0", "published_at": "2026-12-05T00:00:00Z", "body": "notes"})
            if "/MetaCubeX/meta-rules-dat/" in url:
                kind = url.rsplit("/", 2)[1]
                name = url.rsplit("/", 1)[1]
                fname = f"{kind}-{name}"
                if bad_v2["enabled"] and fname == "geosite-cn.srs":
                    # 仅 1 条记录，触发最小条目数拦截
                    return b"SRS\x02" + zlib.compress(b"\x01\x00\x03\x01\x02cn\xff\x00")
                return srs_data[fname]
            return raw_v1[url.rsplit("/", 1)[1].split(".")[0]]

        def check_v2(files_map):
            self.assertEqual(len(files_map), 5)
            if reject_v2["enabled"]:
                raise ValueError("sing-box v2 rejected")

        with tempfile.TemporaryDirectory(dir=SCRATCH) as directory, contextlib.redirect_stdout(io.StringIO()):
            root = Path(directory)
            # 1) 双轨首次同步全部成功
            self.assertEqual(sync.sync(root, get, validator_v2=check_v2, include_v2=True), 0)
            v1_before = (root / "rules-manifest.json").read_bytes()
            v2_before = (root / "rules-v2-manifest.json").read_bytes()
            v2 = json.loads(v2_before)
            self.assertEqual(v2["rulesV2SchemaVersion"], 2)
            self.assertEqual(v2["rulesV2MinAppCode"], 41)
            self.assertEqual(v2["rulesV2TotalEntries"], manifest_assets["totalEntries"])
            self.assertEqual(len(v2["rulesV2Files"]), 5)
            for item in v2["rulesV2Files"]:
                artifact = root / "rules-srs" / (item["sha256"] + ".srs")
                self.assertEqual(hashlib.sha256(artifact.read_bytes()).hexdigest(), item["sha256"])
                self.assertTrue(item["url"].endswith("/rules-srs/" + item["sha256"] + ".srs"))
            self.assertTrue((root / "rule-sources" / "META-RULES-DAT-LICENSE.txt").is_file())

            # 2) 内容不变二次同步保持幂等
            commit_v2["sha"] = "d" * 40
            self.assertEqual(sync.sync(root, get, validator_v2=check_v2, include_v2=True), 0)
            self.assertEqual(v2_before, (root / "rules-v2-manifest.json").read_bytes())
            state = sync.read_json(root / "rules-state.json", {})
            self.assertFalse(state["v2"]["changed"])

            # 3) V2 原生校验拒绝时，回滚保留上一版 V2 清单且不破坏 V1
            reject_v2["enabled"] = True
            self.assertEqual(sync.sync(root, get, validator_v2=check_v2, include_v2=True), 1)
            self.assertEqual(v2_before, (root / "rules-v2-manifest.json").read_bytes())
            self.assertEqual(v1_before, (root / "rules-manifest.json").read_bytes())
            state = sync.read_json(root / "rules-state.json", {})
            self.assertIsNone(state["lastError"])
            self.assertTrue(state["v2"]["lastError"])

            # 4) V2 过小异常包被阈值拦截，旧 V2 清单依然不变
            reject_v2["enabled"] = False
            bad_v2["enabled"] = True
            self.assertEqual(sync.sync_v2(root, get, validator=check_v2), 1)
            self.assertEqual(v2_before, (root / "rules-v2-manifest.json").read_bytes())


if __name__ == "__main__":
    unittest.main(verbosity=2)
