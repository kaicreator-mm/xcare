#!/usr/bin/env python3
"""给 Caddyfile 的 ci.kaicreator.com:8443 站点块加 /location/* 路由(幂等)。

用法: python3 patch_caddy.py <Caddyfile> <输出文件>
- 路由已存在:原样输出,不动。
- 锚点(Woodpecker 的 reverse_proxy 127.0.0.1:8000)在站点块里不是恰好一处:直接报错退出,不猜。

只写输出文件,不碰原文件;由调用方 validate 后再替换。
"""
import sys

PORT = 8790
SITE = "ci.kaicreator.com:8443 {"
ANCHOR = "\treverse_proxy 127.0.0.1:8000"
BEGIN = "\t# BEGIN LOCATION TRACKER INGEST\n"
END = "\t# END LOCATION TRACKER INGEST\n"
BLOCK = BEGIN + "\thandle /location/* {\n\t\treverse_proxy 127.0.0.1:%d\n\t}\n" % PORT + END


def patch(text: str) -> tuple[str, bool]:
    """@return (新内容, 是否改动)"""
    if BEGIN in text:
        return text, False
    if text.count(SITE) != 1:
        raise SystemExit(f"error: site block {SITE!r} found {text.count(SITE)} times, expected 1")
    start = text.index(SITE)
    end = text.index("\n}", start)  # 站点块的收尾 "}"
    block = text[start:end]
    if block.count(ANCHOR) != 1:
        raise SystemExit(f"error: anchor {ANCHOR!r} found {block.count(ANCHOR)} times in the ci block, expected 1")
    return text[:start] + block.replace(ANCHOR, BLOCK + ANCHOR) + text[end:], True


def main() -> int:
    if len(sys.argv) != 3:
        print(__doc__, file=sys.stderr)
        return 2
    with open(sys.argv[1], encoding="utf-8") as f:
        text = f.read()
    new_text, changed = patch(text)
    with open(sys.argv[2], "w", encoding="utf-8", newline="\n") as f:
        f.write(new_text)
    print("route inserted" if changed else "route already present, nothing to do")
    return 0


if __name__ == "__main__":
    sys.exit(main())
