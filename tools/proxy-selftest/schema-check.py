#!/usr/bin/env python3
"""使用 sing-box 官方 JSON Schema 校验导出的运行时配置，防止字段拼写错误或版本不兼容字段。"""
import json
import os
import sys


def resolve_ref(schema, ref):
    """按 $defs 路径解析引用对象。"""
    return schema["$defs"][ref.split("/")[-1]]


def collect_flat_props(schema, node):
    """合并对象节点自身的 properties 与 allOf 引用的非 oneOf 属性。"""
    props = {}
    for part in node.get("allOf", []):
        ref = part.get("$ref")
        if ref:
            props.update(collect_flat_props(schema, resolve_ref(schema, ref)))
        else:
            props.update(part.get("properties", {}))
    props.update(node.get("properties", {}))
    return props


def load_props(schema, name, action, logical=False):
    """合并 Rule/DNSRule 普通或 logical 分支中对应 action 的合法字段集合。"""
    branches = schema["$defs"][name]["oneOf"]
    template = branches[0]
    if logical:
        for b in branches:
            if "logical" in str(b):
                template = b
                break
    props = {}
    for part in template.get("allOf", []):
        ref = part.get("$ref")
        if not ref:
            props.update(part.get("properties", {}))
            continue
        for branch in resolve_ref(schema, ref)["oneOf"]:
            branch_props = branch.get("properties", {})
            if branch_props.get("action", {}).get("const") == action:
                props.update(branch_props)
    props.update(template.get("properties", {}))
    return props


def check_typed_fields(obj, props, where):
    """校验对象各字段是否在允许集合内以及基础类型是否匹配。"""
    errors = []
    for key, value in obj.items():
        if key not in props:
            errors.append(f"{where}: 未知字段 '{key}'")
            continue
        schema_type = props[key].get("type")
        if schema_type == "boolean" and not isinstance(value, bool):
            errors.append(f"{where}: '{key}' 必须为 boolean")
        elif schema_type == "array" and not isinstance(value, list):
            errors.append(f"{where}: '{key}' 必须为 array")
        elif schema_type == "string" and not isinstance(value, str):
            errors.append(f"{where}: '{key}' 必须为 string")
        elif schema_type == "integer" and (isinstance(value, bool) or not isinstance(value, int)):
            errors.append(f"{where}: '{key}' 必须为 integer")
    return errors


def check_rule_set_refs(rule, kind, defined_rule_sets, where):
    """递归校验 rule_set 引用（含 logical 嵌套子规则）。"""
    errors = []
    if not isinstance(rule, dict):
        return errors
    rule_sets = rule.get("rule_set")
    if isinstance(rule_sets, list):
        for tag in rule_sets:
            if not isinstance(tag, str) or not tag:
                errors.append(f"{where}: rule_set 项必须为非空字符串")
            elif defined_rule_sets is not None and tag not in defined_rule_sets:
                errors.append(f"{where}: 引用了未声明的 rule_set '{tag}'")
            elif kind == "dns" and not rule.get("match_response") and tag.startswith("geoip-"):
                errors.append(f"{where}: 非 match_response 的 dns.rules 禁止引用纯 IP 规则集 '{tag}'")
    if rule.get("type") == "logical" and isinstance(rule.get("rules"), list):
        for idx, sub in enumerate(rule["rules"]):
            errors += check_rule_set_refs(sub, kind, defined_rule_sets, f"{where}.rules[{idx}]")
    return errors


def check_rule(schema, rule, kind, defined_rule_sets, where):
    """校验单条路由规则或 DNS 规则。"""
    errors = []
    action = rule.get("action")
    name = "Rule" if kind == "route" else "DNSRule"
    if action is None:
        return [f"{where}: 缺少 action"]
    is_logical = rule.get("type") == "logical"
    props = load_props(schema, name, action, logical=is_logical)
    if "action" not in props:
        return [f"{where}: action '{action}' 对 {name} 非法"]
    errors += check_typed_fields(rule, props, where)
    if action == "route" and kind == "route" and "outbound" not in rule:
        errors.append(f"{where}: route 动作缺少 outbound")
    if action == "route" and kind == "dns" and "server" not in rule:
        errors.append(f"{where}: dns route 动作缺少 server")
    errors += check_rule_set_refs(rule, kind, defined_rule_sets, where)
    return errors


def check_dns(schema, config, defined_rule_sets, path):
    """校验顶层 dns 对象、servers 列表及 rules 引用完整性。"""
    errors = []
    dns = config.get("dns", {})
    dns_props = collect_flat_props(schema, schema["$defs"]["DNS"])
    errors += check_typed_fields(dns, dns_props, f"{path} dns")

    server_branches = {}
    default_branch = None
    for branch in schema["$defs"]["DNSServer"]["oneOf"]:
        props = collect_flat_props(schema, branch)
        const_type = props.get("type", {}).get("const")
        if const_type:
            server_branches[const_type] = props
        else:
            default_branch = props

    server_tags = set()
    for idx, server in enumerate(dns.get("servers", []) or []):
        where = f"{path} dns.servers[{idx}]"
        stype = server.get("type")
        if not stype:
            errors.append(f"{where}: 缺少 type")
            continue
        props = server_branches.get(stype, default_branch)
        if not props:
            errors.append(f"{where}: 未知 DNS server type '{stype}'")
            continue
        errors += check_typed_fields(server, props, where)
        tag = server.get("tag")
        if not tag:
            errors.append(f"{where}: 缺少 tag")
        else:
            server_tags.add(tag)

    final_dns = dns.get("final")
    if final_dns and final_dns not in server_tags:
        errors.append(f"{path} dns.final 引用了未定义的 server '{final_dns}'")
    resolver = config.get("route", {}).get("default_domain_resolver")
    if isinstance(resolver, str) and resolver and resolver not in server_tags:
        errors.append(f"{path} route.default_domain_resolver 引用了未定义的 server '{resolver}'")

    for idx, rule in enumerate(dns.get("rules", []) or []):
        errors += check_rule(schema, rule, "dns", defined_rule_sets, f"{path} dns.rules[{idx}]")
    return errors


def check_rule_sets(schema, config, path):
    """校验 route.rule_set 定义，并返回全部已声明的规则集 tag 集合。"""
    errors = []
    defined = set()
    route = config.get("route", {})
    rule_sets = route.get("rule_set")
    if rule_sets is None:
        return defined, errors
    if not isinstance(rule_sets, list):
        return defined, [f"{path} route.rule_set 必须为 array"]

    branches = {}
    inline_props = None
    for branch in schema["$defs"]["RuleSet"]["oneOf"]:
        props = collect_flat_props(schema, branch)
        const_type = props.get("type", {}).get("const")
        if const_type:
            branches[const_type] = props
        else:
            inline_props = props

    for idx, item in enumerate(rule_sets):
        where = f"{path} route.rule_set[{idx}]"
        if not isinstance(item, dict):
            errors.append(f"{where}: 规则集定义必须为 object")
            continue
        rtype = item.get("type", "")
        props = branches.get(rtype, inline_props if rtype in ("", "inline") else None)
        if not props:
            errors.append(f"{where}: 不支持的 rule_set type '{rtype}'")
            continue
        errors += check_typed_fields(item, props, where)
        tag = item.get("tag")
        if not isinstance(tag, str) or not tag:
            errors.append(f"{where}: 缺少有效 tag")
        else:
            defined.add(tag)
        if rtype == "local":
            fmt = item.get("format")
            if fmt not in ("source", "binary"):
                errors.append(f"{where}: local rule_set 的 format 非法: '{fmt}'")
            if not item.get("path"):
                errors.append(f"{where}: local rule_set 缺少 path")
    return defined, errors


def check_config(schema, path):
    """校验单个完整 sing-box 运行时配置 JSON。"""
    with open(path, encoding="utf-8") as handle:
        config = json.load(handle)
    errors = []
    for name in ("dns", "route", "inbounds", "outbounds", "experimental", "log"):
        if name not in config:
            errors.append(f"{path}: 缺少顶层字段 '{name}'")

    defined_rule_sets, rs_errors = check_rule_sets(schema, config, path)
    errors += rs_errors
    errors += check_dns(schema, config, defined_rule_sets, path)

    route = config.get("route", {})
    route_props = collect_flat_props(schema, schema["$defs"]["RouteOptions"])
    errors += check_typed_fields(route, route_props, f"{path} route")
    for idx, rule in enumerate(route.get("rules", []) or []):
        errors += check_rule(schema, rule, "route", defined_rule_sets, f"{path} route.rules[{idx}]")

    outbound_tags = {o.get("tag") for o in config.get("outbounds", []) or [] if isinstance(o, dict) and o.get("tag")}
    final_out = route.get("final")
    if final_out and final_out not in outbound_tags:
        errors.append(f"{path} route.final 引用了未定义的 outbound '{final_out}'")
    return errors


def main():
    args = sys.argv[1:]
    schema_path = os.environ.get("SINGBOX_SCHEMA", "")
    if args[:1] == ["--schema"]:
        schema_path = args[1]
        args = args[2:]
    if not schema_path:
        print("SINGBOX_SCHEMA not set: skipping sing-box schema check")
        return 0
    with open(schema_path, encoding="utf-8") as handle:
        schema = json.load(handle)
    failures = []
    for path in args:
        failures += check_config(schema, path)
    for failure in failures:
        print("FAIL: " + failure, file=sys.stderr)
    if failures:
        return 1
    print(f"sing-box schema check passed ({len(args)} configs)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
