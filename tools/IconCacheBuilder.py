#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
IconCacheBuilder.py —— 离线收集物品图标缓存（不联网、不启动游戏）

用途
----
解析本地 Minecraft 客户端 jar / mods jar / resourcepacks（zip 或目录）里的
物品与方块贴图，按物品 id 建立 <item id> -> 图标 PNG 的离线缓存，并生成
icons.json 与 SUMMARY.md。适合"离线/测试/未来自绘 GUI 或图集"使用。

数据源与优先级（后面的覆盖前面的，即后面的优先级更高）
------------------------------------------------------
1. 客户端 jar：<instance>/1.21.1.jar 的 assets/minecraft/textures/**（item / block / 其它）
2. mods jar：<instance>/mods/*.jar 的 assets/<ns>/textures/**（按文件名排序，后出现者覆盖）
3. resourcepacks：
   - 优先读 <instance>/options.txt 的 resourcePacks 列表（按存档顺序，越靠后优先级越高，
     这与游戏内"列表靠上=优先级更高"一致）；
   - 未激活的资源包默认跳过（SUMMARY 中会列出），加 --include-inactive-packs 可纳入；
   - options.txt 缺失/解析失败时退回"目录内按文件名排序"。

物品 id 清单
------------
- <project>/src/main/resources/assets/agopcontainerindex/item_names.json 的 key
  （单行 JSON： "oak_log": "Oak Log" 这类，2385 个 key；其中带 '.' 的是翻译变体，
   会归一化到其基础物品 id，例如 shield.black -> shield）；
- <instance>/config/agop-container-index/**/*.json 索引文件里出现过的物品 id
  （扫描容器后生成的真实物品 id，可能包含模组物品）。

查找规则（对每个 id，namespace 缺省视为 minecraft）
---------------------------------------------------
1. assets/<ns>/textures/item/<path>.png
2. assets/<ns>/textures/block/<path>.png
3. assets/<ns>/textures/<path>.png
4. 以上都没有时，解析 assets/<ns>/models/item/<path>.json（或 models/block/<path>.json）
   的 parent 链与 textures 引用，取第一个可用的贴图（例如按钮/台阶/栅栏等方块物品
   在物品栏里其实复用木板贴图，靠模型解析才能拿到）。
若对应 .mcmeta 存在（任意来源层），标注 animated=true，但仍保留 PNG 原图。

产物
----
<out>/icons/<ns>/<path>.png      原样拷贝的贴图
<out>/icons.json                 { "<item id>": {"path","source","animated","size"} }
<out>/SUMMARY.md                 统计 / 缺失清单（前 100）/ 建议

用法（项目根目录，PowerShell 7 或 cmd）
---------------------------------------
    python -X utf8 tools\\IconCacheBuilder.py
    python -X utf8 tools\\IconCacheBuilder.py --instance "D:\\...\\versions\\1.21.1"
    python -X utf8 tools\\IconCacheBuilder.py --out build\\icon-cache --include-inactive-packs
    python -X utf8 tools\\IconCacheBuilder.py --help

特性 / 约束
-----------
- 纯标准库（zipfile/json/pathlib），离线运行；
- 幂等：每次运行先清空 <out>/icons 再重建，icons.json / SUMMARY.md 覆盖写；
- jar 内同名重复条目：同一来源内"先出现者"生效（用 ZipInfo 读取，避免 read(name) 歧义）；
- 路径穿越防护：物品 id 的 namespace/路径逐段校验 [A-Za-z0-9_.-]+ 且拒绝 "."/".."，
  写文件前再用 resolve() 确认目标仍在 <out>/icons 内；
- 失败不静默：无法读取的 jar、非法 id、坏 PNG 都会打印原因并计入 SUMMARY；
- 同名贴图缺失时会兜底解析 item/block 模型 JSON 的 textures 引用（按钮/台阶等复用贴图）；
- 对非标准 zip（本地头与中央目录名字/CRC/尺寸不一致）做了容错，PNG 结构完整即接受并记录；
- 不拆动画帧、不缩放、不访问网络。
"""

from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import struct
import sys
import zipfile
import zlib
from collections import Counter
from datetime import datetime
from pathlib import Path

# ---------------------------------------------------------------------------
# 常量
# ---------------------------------------------------------------------------

PNG_SIG = b"\x89PNG\r\n\x1a\n"
# assets/<ns>/textures/<rel>  (rel 形如 item/oak_log.png)
TEXTURE_RE = re.compile(r"^assets/([^/]+)/textures/(.+)$")
PNG_SUFFIX = ".png"
MCMETA_SUFFIX = ".png.mcmeta"
MODEL_RE = re.compile(r"^assets/([^/]+)/models/(.+\.json)$")
NS_RE = re.compile(r"^[A-Za-z0-9_.-]+$")
SEG_RE = re.compile(r"^[A-Za-z0-9_.-]+$")
ITEM_NAMES_REL = "src/main/resources/assets/agopcontainerindex/item_names.json"
VERSION_JAR_NAME = "1.21.1.jar"
PNG_IEND = b"\x00\x00\x00\x00IEND\xaeB`\x82"
# 模型里选贴图变量的优先顺序（item/generated 用 layer0，方块模型用 all/texture/side…）
MODEL_TEXTURE_KEYS = [
    "layer0", "layer1", "layer2", "layer3", "all", "texture", "side", "cross",
    "rail", "torch", "wall", "bars", "fan", "end", "top", "bottom", "particle",
    "front", "back", "up", "down", "north", "south", "east", "west", "plant",
]


# ---------------------------------------------------------------------------
# 基础工具
# ---------------------------------------------------------------------------

def setup_console() -> None:
    """尽量把标准输出/错误设为 UTF-8，避免 Windows 控制台 GBK 乱码。"""
    for stream in (sys.stdout, sys.stderr):
        try:
            stream.reconfigure(encoding="utf-8", errors="replace")
        except Exception:
            pass


def log(msg: str = "") -> None:
    print(msg, flush=True)


def fail(message: str) -> None:
    log("[失败] " + message)


def die(message: str) -> "NoReturn":  # type: ignore[name-defined]
    fail(message)
    log("")
    log("终止：关键数据源缺失，无法继续。")
    raise SystemExit(1)


def png_size(data: bytes):
    """解析 PNG 的 IHDR 得到 (width, height)；不是合法 PNG 返回 None。"""
    if len(data) < 24 or not data.startswith(PNG_SIG):
        return None
    if data[12:16] != b"IHDR":
        return None
    width, height = struct.unpack(">II", data[16:24])
    if width <= 0 or height <= 0:
        return None
    return width, height


def is_complete_png(data: bytes) -> bool:
    """
    结构完整性检查：PNG 头 + IHDR + 结尾 IEND 块 + 尺寸合理。

    用于容忍个别第三方资源包"PNG 内容已更新但 zip 元数据/CRC 没更新"的情况——
    只要 PNG 本身是完整可解码的，就值得收进图标缓存。
    """
    size = png_size(data)
    if size is None:
        return False
    width, height = size
    if width > 4096 or height > 4096:
        return False
    return data.endswith(PNG_IEND)


class CrcMismatchError(Exception):
    """zip 条目 CRC 校验失败，但数据已解压出来（附带数据供调用方判断是否可容忍）。"""

    def __init__(self, data: bytes, expected_crc: int, actual_crc: int, entry_name: str):
        self.data = data
        self.expected_crc = expected_crc
        self.actual_crc = actual_crc
        self.entry_name = entry_name
        super().__init__(
            f"zip 条目 CRC 校验失败: {entry_name}"
            f"（期望 {expected_crc:08x}，实际 {actual_crc:08x}）"
        )


def human_size(num_bytes: int) -> str:
    size = float(num_bytes)
    for unit in ("B", "KB", "MB", "GB"):
        if size < 1024.0 or unit == "GB":
            if unit == "B":
                return f"{int(size)} B"
            return f"{size:.1f} {unit}"
        size /= 1024.0
    return f"{num_bytes} B"


def write_text_atomic(path: Path, text: str) -> None:
    """UTF-8 + 先写 .tmp 再 os.replace，避免半截文件。"""
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + ".tmp")
    with open(tmp, "w", encoding="utf-8", newline="\n") as fh:
        fh.write(text)
    os.replace(tmp, path)


def load_json(path: Path):
    with open(path, "r", encoding="utf-8") as fh:
        return json.load(fh)


# ---------------------------------------------------------------------------
# 物品 id 清单
# ---------------------------------------------------------------------------

def split_item_id(item_id: str):
    """
    解析物品 id -> (namespace, path)；非法时返回 (None, 原因)。
    缺省 namespace 视为 minecraft。逐段防路径穿越。
    """
    if not isinstance(item_id, str):
        return None, "id 不是字符串"
    text = item_id.strip()
    if not text:
        return None, "空 id"
    if ":" in text:
        ns, path = text.split(":", 1)
    else:
        ns, path = "minecraft", text
    if not ns or not NS_RE.fullmatch(ns) or ns in (".", ".."):
        return None, f"非法 namespace: {ns!r}"
    if not path:
        return None, "空 path"
    for seg in path.split("/"):
        if not seg or not SEG_RE.fullmatch(seg) or seg in (".", ".."):
            return None, f"非法路径段: {seg!r}"
    return (ns, path), None


def normalize_item_names(raw: dict):
    """
    item_names.json 归一化：
      - 不带 '.' 的 key 就是物品 path；
      - 带 '.' 的是翻译变体（shield.black / bundle.fullness / tipped_arrow.effect.*），
        映射到第一个 '.' 之前的基础 path，且仅当该基础 path 本身出现在无点 key 中；
      - 其余（如 spawn.not_valid）不是物品 id，跳过并在 SUMMARY 里说明。
    返回 (ids:set, plain_count, dotted_mapped:int, skipped_translation:list)
    """
    plain = [k for k in raw if isinstance(k, str) and "." not in k and k]
    plain_set = set(plain)
    ids = {"minecraft:" + k for k in plain}
    dotted_mapped = 0
    skipped = []
    for key in raw:
        if not isinstance(key, str) or "." not in key:
            continue
        base = key.split(".", 1)[0]
        if base in plain_set:
            ids.add("minecraft:" + base)
            dotted_mapped += 1
        else:
            skipped.append(key)
    return ids, len(plain), dotted_mapped, skipped


def _walk_collect_item_ids(node, found: set) -> None:
    """递归找出 JSON 里所有 {"items": {id: count}} 的物品 id（兼容旧格式）。"""
    if isinstance(node, dict):
        items = node.get("items")
        if isinstance(items, dict):
            for key, value in items.items():
                if isinstance(key, str) and isinstance(value, (int, float)):
                    found.add(key)
        for value in node.values():
            _walk_collect_item_ids(value, found)
    elif isinstance(node, list):
        for value in node:
            _walk_collect_item_ids(value, found)


def collect_config_item_ids(config_root: Path):
    """扫描 config/agop-container-index/**/*.json 里容器 items 的物品 id。"""
    found = set()
    files = 0
    errors = []
    if not config_root.is_dir():
        return found, files, errors
    for path in sorted(config_root.rglob("*.json")):
        files += 1
        try:
            data = load_json(path)
        except Exception as exc:  # noqa: BLE001 - 单个坏索引文件不应中断
            errors.append(f"{path}: {exc}")
            continue
        _walk_collect_item_ids(data, found)
    return found, files, errors


# ---------------------------------------------------------------------------
# 数据源
# ---------------------------------------------------------------------------

class Source:
    """一个贴图来源：客户端 jar / mod jar / 资源包 zip / 资源包目录。"""

    __slots__ = ("label", "kind", "path", "zf", "raw_fp", "root_dir",
                 "entries", "mcmeta", "models", "error")

    def __init__(self, label: str, kind: str, path: Path):
        self.label = label
        self.kind = kind          # client | mod | resourcepack
        self.path = path
        self.zf = None            # zipfile.ZipFile（仅 zip 来源，用于列目录）
        self.raw_fp = None        # 二进制文件句柄（仅 zip 来源，用于自读条目内容）
        self.root_dir = None      # 目录来源
        self.entries = {}         # "ns/<textures 下相对路径>" -> ZipInfo 或 Path
        self.mcmeta = set()       # 有 .png.mcmeta 的 "ns/<相对路径>"
        self.models = {}          # "ns/<models 下相对路径去掉 .json>" -> ZipInfo 或 Path
        self.error = None

    def open(self) -> bool:
        try:
            if self.path.is_dir():
                self.root_dir = self.path
                return True
            self.zf = zipfile.ZipFile(self.path)
            self.raw_fp = open(self.path, "rb")
            return True
        except Exception as exc:  # noqa: BLE001 - 坏的 jar 跳过并汇报
            self.error = f"{type(exc).__name__}: {exc}"
            return False

    def scan(self) -> int:
        """枚举来源内贴图条目，返回条目数（用于统计）。"""
        if self.root_dir is not None:
            return self._scan_dir()
        return self._scan_zip()

    def _scan_zip(self) -> int:
        try:
            infos = self.zf.infolist()
        except Exception as exc:  # noqa: BLE001
            self.error = f"读取条目失败: {exc}"
            return 0
        count = 0
        for info in infos:
            if info.is_dir():
                continue
            name = info.filename
            if not name.startswith("assets/"):
                continue
            model_match = MODEL_RE.match(name)
            if model_match:
                model_ns, model_rel = model_match.group(1), model_match.group(2)
                if NS_RE.fullmatch(model_ns) and _safe_rel(model_rel):
                    key = model_ns + "/" + model_rel[: -len(".json")]
                    if key not in self.models:
                        self.models[key] = info
                continue
            match = TEXTURE_RE.match(name)
            if not match:
                continue
            ns, rel = match.group(1), match.group(2)
            if not NS_RE.fullmatch(ns) or not _safe_rel(rel):
                continue
            count += 1
            key = ns + "/" + rel
            if rel.endswith(PNG_SUFFIX):
                # 同名重复条目：先出现者生效
                if key not in self.entries:
                    self.entries[key] = info
            elif rel.endswith(MCMETA_SUFFIX):
                self.mcmeta.add(ns + "/" + rel[: -len(MCMETA_SUFFIX)] + PNG_SUFFIX)
        return count

    def _scan_dir(self) -> int:
        count = 0
        root = self.root_dir
        for current, _dirs, files in os.walk(root):
            for filename in files:
                full = Path(current) / filename
                try:
                    rel_os = full.relative_to(root)
                except ValueError:
                    continue
                rel = rel_os.as_posix()
                if not rel.startswith("assets/"):
                    continue
                model_match = MODEL_RE.match(rel)
                if model_match:
                    model_ns, model_rel = model_match.group(1), model_match.group(2)
                    if NS_RE.fullmatch(model_ns) and _safe_rel(model_rel):
                        key = model_ns + "/" + model_rel[: -len(".json")]
                        if key not in self.models:
                            self.models[key] = full
                    continue
                match = TEXTURE_RE.match(rel)
                if not match:
                    continue
                ns, tex_rel = match.group(1), match.group(2)
                if not NS_RE.fullmatch(ns) or not _safe_rel(tex_rel):
                    continue
                count += 1
                key = ns + "/" + tex_rel
                if tex_rel.endswith(PNG_SUFFIX):
                    if key not in self.entries:
                        self.entries[key] = full
                elif tex_rel.endswith(MCMETA_SUFFIX):
                    self.mcmeta.add(ns + "/" + tex_rel[: -len(MCMETA_SUFFIX)] + PNG_SUFFIX)
        return count

    def read(self, entry) -> bytes:
        if isinstance(entry, zipfile.ZipInfo):
            return self._read_zip_entry(entry)
        return entry.read_bytes()

    def _read_zip_entry(self, info: zipfile.ZipInfo) -> bytes:
        """
        自读 zip 条目内容（不走 ZipFile.open）。

        原因：实例里的"彩虹像素"资源包是不标准 zip ——
          * 文件整体前面多了 4 字节前缀（中央目录里的 offset 都偏了 4，Python 会自动补偿 concat）；
          * 中央目录里部分条目的 compress_size/file_size 与本地文件头不一致（crc 却是对的）；
          * 本地文件头里的文件名是大写、中央目录是小写（ZipFile.open 会直接报名字不一致）。
        因此这里按中央目录的 header_offset 定位本地文件头，拿到数据起点后直接从文件里
        流式解压到 deflate 流结束，最后用中央目录的 CRC32 校验内容正确性，绕开尺寸/名字
        不一致的问题；对标准 zip 同样适用（CRC 校验保证不会读到脏数据）。
        """
        if self.raw_fp is None:
            raise RuntimeError("来源未打开")
        fp = self.raw_fp
        fp.seek(info.header_offset)
        header = fp.read(30)
        if len(header) != 30 or header[0:4] != b"PK\x03\x04":
            raise RuntimeError(f"zip 本地文件头无效: {info.filename}")
        flags = struct.unpack("<H", header[6:8])[0]
        method = struct.unpack("<H", header[8:10])[0]
        name_len, extra_len = struct.unpack("<HH", header[26:30])
        if flags & 0x0001:
            raise RuntimeError(f"zip 条目已加密，无法读取: {info.filename}")
        data_start = info.header_offset + 30 + name_len + extra_len
        fp.seek(data_start)

        if method == 0:  # stored：用中央目录（或本地头）的尺寸读
            stored_size = info.compress_size or struct.unpack("<I", header[18:22])[0]
            data = fp.read(stored_size)
            if len(data) != stored_size:
                raise RuntimeError(f"zip 数据截断: {info.filename}")
        else:
            if method == 8:
                decomp = zlib.decompressobj(-15)
            elif method == 12:
                import bz2
                decomp = bz2.BZ2Decompressor()
            elif method == 14:
                import lzma
                decomp = lzma.LZMADecompressor()
            else:
                raise RuntimeError(f"不支持的 zip 压缩方法 {method}: {info.filename}")
            chunks = []
            total = 0
            while not decomp.eof:
                chunk = fp.read(65536)
                if not chunk:
                    break
                out = decomp.decompress(chunk)
                if out:
                    chunks.append(out)
                    total += len(out)
                    if total > 32 * 1024 * 1024:
                        raise RuntimeError(f"zip 条目解压后过大（>32MB）: {info.filename}")
            data = b"".join(chunks)
            if not decomp.eof:
                raise RuntimeError(f"zip 压缩流不完整: {info.filename}")

        if info.CRC:
            import binascii
            actual_crc = binascii.crc32(data) & 0xFFFFFFFF
            if actual_crc != info.CRC:
                # 少数第三方资源包（如"彩虹像素"）PNG 内容更新过但 zip 元数据没更新；
                # 交给调用方判断 PNG 是否结构完整，再决定接受还是报错。
                raise CrcMismatchError(data, info.CRC, actual_crc, info.filename)
        return data

    def size_hint(self) -> int:
        """来源里相关贴图条目数（扫描统计用）。"""
        return len(self.entries)

    def close(self) -> None:
        if self.zf is not None:
            try:
                self.zf.close()
            except Exception:
                pass
            self.zf = None
        if self.raw_fp is not None:
            try:
                self.raw_fp.close()
            except Exception:
                pass
            self.raw_fp = None


def _safe_rel(rel: str) -> bool:
    """贴图相对路径安全检查（不用于写盘，只是过滤异常条目）。"""
    if not rel or len(rel) > 512 or "\\" in rel:
        return False
    for seg in rel.split("/"):
        if not seg or seg in (".", ".."):
            return False
    return True


def parse_options_resourcepacks(options_path: Path):
    """从 options.txt 读取 resourcePacks 列表（返回原始条目字符串列表，失败返回 None）。"""
    if not options_path.is_file():
        return None
    try:
        for line in options_path.read_text(encoding="utf-8", errors="replace").splitlines():
            if line.startswith("resourcePacks:"):
                raw = line[len("resourcePacks:"):].strip()
                data = json.loads(raw)
                if isinstance(data, list):
                    return [str(item) for item in data]
                return None
    except Exception:
        return None
    return None


def discover_resourcepacks(instance_dir: Path, include_inactive: bool):
    """
    解析激活的资源包（按 options.txt 顺序，越靠后优先级越高）。
    返回 (active_paths, inactive_paths, notes)
    """
    packs_dir = instance_dir / "resourcepacks"
    notes = []
    active = []
    if not packs_dir.is_dir():
        return active, [], notes
    all_packs = []
    for child in sorted(packs_dir.iterdir(), key=lambda p: p.name.lower()):
        if child.is_file() and child.suffix.lower() in (".zip", ".jar"):
            all_packs.append(child)
        elif child.is_dir():
            # 目录形式的资源包需要 pack.mcmeta 才算合法
            if (child / "pack.mcmeta").is_file():
                all_packs.append(child)
    if not all_packs:
        return active, [], notes

    stored = parse_options_resourcepacks(instance_dir / "options.txt")
    if stored is None:
        notes.append("options.txt 中没有 resourcePacks 或解析失败，回退为按文件名排序合并全部资源包。")
        return all_packs, [], notes

    active_set = set()
    missing_refs = []
    for entry in stored:
        entry = entry.strip()
        if not entry:
            continue
        target = None
        if entry.startswith("file/"):
            target = packs_dir / entry[len("file/"):]
        elif entry.startswith("folder/"):
            target = packs_dir / entry[len("folder/"):]
        else:
            # vanilla / fabric / continuity:xxx 等内置包，没有文件系统中的贴图目录
            continue
        if target is not None and target.exists():
            active.append(target)
            active_set.add(target.resolve())
        else:
            missing_refs.append(entry)
    if missing_refs:
        notes.append("options.txt 引用的资源包文件不存在，已忽略: " + ", ".join(missing_refs))
    if not active:
        notes.append("没有找到激活的文件型资源包，回退为全部资源包。")
        return all_packs, [], notes

    inactive = [p for p in all_packs if p.resolve() not in active_set]
    if include_inactive and inactive:
        notes.append("按 --include-inactive-packs 纳入未激活资源包（优先级低于已激活包）。")
        return inactive + active, [], notes
    return active, inactive, notes


def build_sources(instance_dir: Path, include_inactive: bool):
    """组装全部来源（列表顺序 = 优先级从低到高）。返回 (sources, notes, inactive_packs)"""
    notes = []
    sources = []

    # 1) 客户端 jar
    client_jar = instance_dir / VERSION_JAR_NAME
    if not client_jar.is_file():
        candidates = sorted(instance_dir.glob("1.21.1*.jar"), key=lambda p: p.name.lower())
        if candidates:
            client_jar = candidates[0]
            notes.append(f"未找到 {VERSION_JAR_NAME}，改用 {client_jar.name} 作为客户端 jar。")
        else:
            die(f"找不到客户端 jar：{instance_dir / VERSION_JAR_NAME}")
    sources.append(Source("client", "client", client_jar))

    # 2) mods jar（按文件名排序；后出现者覆盖前者）
    mods_dir = instance_dir / "mods"
    mod_jars = []
    if mods_dir.is_dir():
        mod_jars = sorted(mods_dir.glob("*.jar"), key=lambda p: p.name.lower())
    for jar in mod_jars:
        sources.append(Source("mod:" + jar.name, "mod", jar))

    # 3) 资源包（最高优先级）
    active_packs, inactive_packs, rp_notes = discover_resourcepacks(instance_dir, include_inactive)
    notes.extend(rp_notes)
    for pack in active_packs:
        sources.append(Source("resourcepack:" + pack.name, "resourcepack", pack))

    notes.append(f"扫描来源：客户端 jar 1 个，mod jar {len(mod_jars)} 个，资源包 {len(active_packs)} 个。")
    if inactive_packs:
        notes.append("未激活资源包（默认跳过）：" + ", ".join(p.name for p in inactive_packs))
    return sources, notes, inactive_packs


# ---------------------------------------------------------------------------
# 物品模型解析（同名贴图找不到时的兜底）
# ---------------------------------------------------------------------------

def parse_model_ref(ref) -> "tuple[str, str] | None":
    """解析模型/贴图引用 "ns:path" 或 "path"（缺省 ns=minecraft）。"""
    if not isinstance(ref, str) or not ref.strip():
        return None
    text = ref.strip()
    if ":" in text:
        ns, path = text.split(":", 1)
    else:
        ns, path = "minecraft", text
    if not NS_RE.fullmatch(ns) or not _safe_rel(path):
        return None
    return ns, path


class ModelResolver:
    """
    把物品模型 JSON 解析成一张贴图 key（"ns/<textures 下相对路径>.png"）。

    用途：按钮 / 台阶 / 楼梯 / 栅栏 / 压力板 / 墙 等方块物品在物品栏里是用
    block 模型的几何 + 木板等共享贴图渲染的，没有同名的 item/block 贴图；
    解析 models/item/<path>.json 的 parent 链 + textures 引用就能拿到实际贴图。

    只做"第一个可用贴图"的近似（真实 GUI 是多面 3D 渲染），作为图标缓存足够。
    """

    def __init__(self, model_winners, winners):
        self.model_winners = model_winners   # "ns/model/rel" -> (Source, ZipInfo/Path)
        self.winners = winners               # "ns/textures/rel" -> (Source, ZipInfo/Path)
        self._cache = {}

    def resolve(self, ns: str, path: str):
        """返回 (texture_key, 说明) 或 (None, 原因)；每次运行内缓存。"""
        cache_key = ns + ":" + path
        if cache_key not in self._cache:
            self._cache[cache_key] = self._resolve_uncached(ns, path)
        return self._cache[cache_key]

    def _resolve_uncached(self, ns: str, path: str):
        base_model = None
        for candidate in (f"{ns}/item/{path}", f"{ns}/block/{path}"):
            if candidate in self.model_winners:
                base_model = candidate
                break
        if base_model is None:
            return None, "无 item/block 模型 JSON"

        # 1) 沿 parent 链一路上溯，收集模型 JSON（子模型优先）
        chain = []
        current = base_model
        visited = set()
        while current and current not in visited and len(chain) < 12:
            visited.add(current)
            found = self.model_winners.get(current)
            if found is None:
                break  # builtin/* 等没有 JSON 的父模型：到此为止
            src, entry = found
            try:
                raw = src.read(entry)
            except CrcMismatchError as exc:
                raw = exc.data  # 元数据坏了但 JSON 能解析就继续用
            except Exception as exc:  # noqa: BLE001
                return None, f"读取模型失败: {current}（{exc}）"
            try:
                model = json.loads(raw.decode("utf-8-sig", errors="replace"))
            except Exception as exc:  # noqa: BLE001
                return None, f"模型 JSON 解析失败: {current}（{exc}）"
            if not isinstance(model, dict):
                return None, f"模型 JSON 不是对象: {current}"
            chain.append(model)
            parent = model.get("parent")
            if not isinstance(parent, str) or not parent:
                break
            parsed = parse_model_ref(parent)
            if parsed is None:
                break
            current = parsed[0] + "/" + parsed[1]

        # 2) 合并 textures：子模型先出现者生效
        textures = {}
        for model in chain:
            tex = model.get("textures")
            if isinstance(tex, dict):
                for key, value in tex.items():
                    if isinstance(key, str) and isinstance(value, str):
                        textures.setdefault(key, value)

        # 3) 解析 "#变量" 引用，按优先级挑一个可用贴图
        def resolve_var(name: str, depth: int = 0):
            if depth > 8:
                return None
            value = textures.get(name)
            if value is None:
                return None
            if value.startswith("#"):
                return resolve_var(value[1:], depth + 1)
            return value

        ordered_keys = MODEL_TEXTURE_KEYS + [k for k in textures if k not in MODEL_TEXTURE_KEYS]
        for var_key in ordered_keys:
            value = resolve_var(var_key)
            if not value:
                continue
            parsed = parse_model_ref(value)
            if parsed is None:
                continue
            texture_key = parsed[0] + "/" + parsed[1]
            if not texture_key.endswith(PNG_SUFFIX):
                texture_key += PNG_SUFFIX
            if texture_key in self.winners:
                return texture_key, f"model:{base_model}"

        # 4) builtin/generated 的隐式 layer0：贴图路径 = 模型自身路径
        implicit_key = base_model + PNG_SUFFIX
        if implicit_key in self.winners:
            return implicit_key, f"model-implicit:{base_model}"
        return None, "模型引用的贴图不存在"


# ---------------------------------------------------------------------------
# 主流程
# ---------------------------------------------------------------------------

def main() -> int:
    setup_console()
    started = datetime.now()

    script_dir = Path(__file__).resolve().parent
    project_root = script_dir.parent
    default_instance = project_root.parent  # <instance>/agop-container-index/tools/..

    parser = argparse.ArgumentParser(
        description="离线解析客户端 jar / mods / resourcepacks，生成物品图标缓存（item id -> PNG）。",
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    parser.add_argument("--instance", type=Path, default=default_instance,
                        help=f"实例目录（默认: {default_instance}）")
    parser.add_argument("--project", type=Path, default=project_root,
                        help=f"模组项目根目录（默认: {project_root}）")
    parser.add_argument("--out", type=Path, default=project_root / "build" / "icon-cache",
                        help="输出目录（默认: <project>/build/icon-cache）")
    parser.add_argument("--include-inactive-packs", action="store_true",
                        help="把 resourcepacks 目录里未激活的资源包也纳入（优先级低于已激活包）")
    args = parser.parse_args()

    instance_dir = args.instance.resolve()
    project_dir = args.project.resolve()
    out_dir = args.out.resolve()
    icons_root = out_dir / "icons"

    log("=" * 78)
    log("AGOP Container Index —— 物品图标离线缓存生成")
    log("=" * 78)
    log(f"实例目录 : {instance_dir}")
    log(f"项目目录 : {project_dir}")
    log(f"输出目录 : {out_dir}")

    item_names_path = project_dir / ITEM_NAMES_REL
    if not item_names_path.is_file():
        die(f"找不到物品名清单：{item_names_path}")

    # ---- 1. 物品 id 清单 ----
    log("")
    log("[1/5] 读取物品 id 清单 ...")
    try:
        raw_names = load_json(item_names_path)
    except Exception as exc:  # noqa: BLE001
        die(f"解析 {item_names_path} 失败：{exc}")
    if not isinstance(raw_names, dict):
        die(f"{item_names_path} 不是 JSON 对象")

    ids, plain_count, dotted_mapped, skipped_translation = normalize_item_names(raw_names)
    config_root = instance_dir / "config" / "agop-container-index"
    config_ids_raw, config_files, config_errors = collect_config_item_ids(config_root)
    config_ids = set()
    invalid_config_ids = []
    for raw_id in config_ids_raw:
        parsed, reason = split_item_id(raw_id)
        if parsed is None:
            invalid_config_ids.append(f"{raw_id!r} ({reason})")
        else:
            config_ids.add(raw_id.strip())
    for message in config_errors:
        fail(f"读取索引文件失败（已跳过）：{message}")

    all_ids = set(ids) | config_ids
    log(f"  item_names.json: 原始 key {len(raw_names)} 个 → 归一化物品 id {len(ids)} 个"
        f"（无点 key {plain_count}，翻译变体映射 {dotted_mapped}，非物品 key 跳过 {len(skipped_translation)}）")
    log(f"  config 索引: 文件 {config_files} 个 → 物品 id {len(config_ids)} 个"
        f"（非法 {len(invalid_config_ids)} 个）")
    log(f"  合并去重后待收集 id 总数: {len(all_ids)}")
    if not all_ids:
        die("物品 id 清单为空")

    # ---- 2. 发现数据源 ----
    log("")
    log("[2/5] 发现数据源 ...")
    sources, source_notes, inactive_packs = build_sources(instance_dir, args.include_inactive_packs)
    for note in source_notes:
        log("  · " + note)

    # ---- 3. 扫描来源，建立 纹理路径 -> 来源 的优先级索引 ----
    log("")
    log("[3/5] 扫描贴图来源 ...")
    scanned = []
    source_failures = []
    try:
        for src in sources:
            if not src.open():
                message = f"{src.label}: 无法打开（{src.error}）"
                fail(message)
                source_failures.append(message)
                continue
            tex_count = src.scan()
            scanned.append(src)
            if src.error:
                message = f"{src.label}: 扫描出错（{src.error}）"
                fail(message)
                source_failures.append(message)
            if tex_count:
                log(f"  · {src.label}: 贴图条目 {tex_count} 个（item/block/其它 PNG + mcmeta）")
        if not any(src.entries for src in scanned):
            die("所有数据源都没有找到任何 assets/*/textures 贴图，无法生成图标缓存")

        # 按优先级从低到高合并，后写覆盖先写
        winners = {}
        model_winners = {}
        mcmeta_keys = set()
        for src in scanned:
            if src.entries or src.mcmeta or src.models:
                log(f"  + 应用 {src.label}（{src.kind}）：候选贴图 {len(src.entries)} 个，"
                    f"模型 {len(src.models)} 个，mcmeta {len(src.mcmeta)} 个")
            winners.update({key: (src, entry) for key, entry in src.entries.items()})
            model_winners.update({key: (src, entry) for key, entry in src.models.items()})
            mcmeta_keys |= src.mcmeta
        log(f"  · 合并后候选贴图 {len(winners)} 个 / 物品模型 {len(model_winners)} 个")
        resolver = ModelResolver(model_winners, winners)
    finally:
        pass  # 关闭动作在流程末尾统一执行

    # ---- 4. 解析每个物品 id ----
    log("")
    log("[4/5] 解析物品 id -> 图标 PNG ...")
    if icons_root.exists():
        shutil.rmtree(icons_root)
    icons_root.mkdir(parents=True, exist_ok=True)
    out_dir.mkdir(parents=True, exist_ok=True)

    icons = {}          # item id -> 元数据
    missing = []
    bad_ids = list(invalid_config_ids)
    failures = []
    crc_warnings = []
    hits_by_source = Counter()
    hits_by_kind = Counter()
    direct_hits = 0     # 同名贴图直接命中
    model_hits = 0      # 通过 item/block 模型解析兜底命中
    animated_count = 0
    total_bytes = 0

    sorted_ids = sorted(all_ids)
    for index, item_id in enumerate(sorted_ids, 1):
        parsed, reason = split_item_id(item_id)
        if parsed is None:
            bad_ids.append(f"{item_id!r} ({reason})")
            continue
        ns, path = parsed
        candidates = [
            f"{ns}/item/{path}.png",
            f"{ns}/block/{path}.png",
            f"{ns}/{path}.png",
        ]
        chosen_key = None
        for candidate in candidates:
            if candidate in winners:
                chosen_key = candidate
                break
        match_method = "direct"
        if chosen_key is None:
            # 兜底：解析物品模型引用的贴图（按钮/台阶/栅栏等复用木板贴图的物品）
            chosen_key, model_reason = resolver.resolve(ns, path)
            match_method = "model"
            if chosen_key is None:
                missing.append(item_id)
                continue

        src, entry = winners[chosen_key]
        data = None
        try:
            data = src.read(entry)
        except CrcMismatchError as exc:
            # 元数据/CRC 坏了但 PNG 结构完整（第三方资源包常见）→ 接受并记 warning
            if is_complete_png(exc.data):
                data = exc.data
                crc_warnings.append(
                    f"{item_id} ← {exc.entry_name}（CRC {exc.expected_crc:08x}≠{exc.actual_crc:08x}，"
                    f"PNG 结构完整，已接受）"
                )
            else:
                message = f"{item_id}: {exc}"
                fail(message)
                failures.append(message)
                continue
        except Exception as exc:  # noqa: BLE001 - 单个贴图读取失败不影响其它
            message = f"{item_id}: 读取贴图失败（{src.label} / {chosen_key}）：{exc}"
            fail(message)
            failures.append(message)
            continue
        size = png_size(data)
        if size is None:
            message = f"{item_id}: 不是合法 PNG（{src.label} / {chosen_key}）"
            fail(message)
            failures.append(message)
            continue

        dest = icons_root / ns / (path + PNG_SUFFIX)
        try:
            dest_resolved = dest.resolve()
            icons_root_resolved = icons_root.resolve()
            if not dest_resolved.is_relative_to(icons_root_resolved):
                raise ValueError("目标路径越出 icons 目录")
            dest.parent.mkdir(parents=True, exist_ok=True)
            with open(dest, "wb") as fh:
                fh.write(data)
        except Exception as exc:  # noqa: BLE001
            message = f"{item_id}: 写入图标失败（{dest}）：{exc}"
            fail(message)
            failures.append(message)
            continue

        rel_output = (Path("icons") / ns / (path + PNG_SUFFIX)).as_posix()
        animated = chosen_key in mcmeta_keys
        if animated:
            animated_count += 1
        icons[item_id] = {
            "path": rel_output,
            "source": src.label,
            "animated": animated,
            "size": [size[0], size[1]],
        }
        if match_method == "direct":
            direct_hits += 1
        else:
            model_hits += 1
        hits_by_source[src.label] += 1
        hits_by_kind[src.kind] += 1
        total_bytes += len(data)
        if index % 300 == 0 or index == len(sorted_ids):
            log(f"  已处理 {index}/{len(sorted_ids)} ...")

    # ---- 5. 写产物 ----
    log("")
    log("[5/5] 写入产物 ...")
    icons_json_path = out_dir / "icons.json"
    summary_path = out_dir / "SUMMARY.md"
    payload = {item_id: icons[item_id] for item_id in sorted(icons)}
    write_text_atomic(
        icons_json_path,
        json.dumps(payload, ensure_ascii=False, indent=2) + "\n",
    )

    hit_count = len(icons)
    total_ids = len(all_ids)
    missing_rate = (len(missing) / total_ids * 100.0) if total_ids else 0.0
    elapsed = (datetime.now() - started).total_seconds()

    source_rows = []
    for src in scanned:
        source_rows.append(
            (src.label, src.kind, len(src.entries), hits_by_source.get(src.label, 0))
        )
    # 命中来源按数量排序（便于阅读），未命中的来源也列出
    source_rows.sort(key=lambda row: (-row[3], row[1], row[0].lower()))

    summary = render_summary(
        generated_at=started.strftime("%Y-%m-%d %H:%M:%S"),
        instance_dir=instance_dir,
        project_dir=project_dir,
        out_dir=out_dir,
        raw_key_count=len(raw_names),
        plain_count=plain_count,
        dotted_mapped=dotted_mapped,
        skipped_translation=skipped_translation,
        config_files=config_files,
        config_count=len(config_ids),
        invalid_config_ids=invalid_config_ids,
        total_ids=total_ids,
        hit_count=hit_count,
        direct_hits=direct_hits,
        model_hits=model_hits,
        model_count=len(model_winners),
        missing=missing,
        missing_rate=missing_rate,
        animated_count=animated_count,
        total_bytes=total_bytes,
        source_rows=source_rows,
        hits_by_kind=hits_by_kind,
        source_notes=source_notes,
        inactive_packs=inactive_packs,
        failures=failures,
        crc_warnings=crc_warnings,
        bad_ids=bad_ids,
        source_failures=source_failures,
        elapsed=elapsed,
        include_inactive=args.include_inactive_packs,
    )
    write_text_atomic(summary_path, summary)

    # 清理：关闭所有打开过的 zip
    for src in sources:
        src.close()

    # ---- 控制台汇总 ----
    log("")
    log("-" * 78)
    log(f"物品 id 总数 : {total_ids}")
    log(f"命中图标     : {hit_count}  ({hit_count / total_ids * 100.0:.1f}%)" if total_ids else "")
    log(f"  同名贴图命中 {direct_hits} 个 / 模型解析兜底 {model_hits} 个")
    log(f"缺失         : {len(missing)}  ({missing_rate:.1f}%)")
    log(f"动画贴图     : {animated_count}")
    log(f"图标总大小   : {human_size(total_bytes)}（{hit_count} 个 PNG 文件）")
    log(f"CRC 容忍     : {len(crc_warnings)} 个（PNG 结构完整但 zip 元数据不符，已接受）")
    log(f"失败/异常    : {len(failures) + len(bad_ids) + len(source_failures)}")
    log(f"耗时         : {elapsed:.1f} 秒")
    log("")
    log("来源分布（最终命中数）：")
    for label, kind, tex_count, hit in source_rows:
        if hit:
            log(f"  - {label:<52} [{kind}] 贴图 {tex_count:>5} → 命中 {hit}")
    log("")
    log(f"产物：{icons_json_path}")
    log(f"      {summary_path}")
    log(f"      {icons_root}\\<ns>\\<path>.png")
    if missing:
        log("")
        log(f"缺失前 10：{', '.join(sorted(missing)[:10])}")
    log("")
    log("完成。" if not failures and not bad_ids and not source_failures else "完成（有失败项，详见 SUMMARY.md）。")
    # 失败项只影响个别条目；只有关键数据源缺失时才用退出码 1
    return 0


# ---------------------------------------------------------------------------
# SUMMARY.md 渲染
# ---------------------------------------------------------------------------

def render_summary(
    *,
    generated_at: str,
    instance_dir: Path,
    project_dir: Path,
    out_dir: Path,
    raw_key_count: int,
    plain_count: int,
    dotted_mapped: int,
    skipped_translation,
    config_files: int,
    config_count: int,
    invalid_config_ids,
    total_ids: int,
    hit_count: int,
    direct_hits: int,
    model_hits: int,
    model_count: int,
    missing,
    missing_rate: float,
    animated_count: int,
    total_bytes: int,
    source_rows,
    hits_by_kind,
    source_notes,
    inactive_packs,
    failures,
    crc_warnings,
    bad_ids,
    source_failures,
    elapsed: float,
    include_inactive: bool,
):
    lines = []
    add = lines.append

    hit_rate = (hit_count / total_ids * 100.0) if total_ids else 0.0
    add("# 物品图标离线缓存（Icon Cache）— 生成摘要")
    add("")
    add(f"- 生成时间：{generated_at}")
    add(f"- 实例目录：`{instance_dir}`")
    add(f"- 项目目录：`{project_dir}`")
    add(f"- 输出目录：`{out_dir}`")
    add("- 生成脚本：`tools/IconCacheBuilder.py`（纯 Python 标准库，离线运行）")
    add("- 目标版本：Minecraft 1.21.1（Fabric 客户端实例）")
    add("")
    add("## 一、总览")
    add("")
    add("| 指标 | 数值 |")
    add("| --- | --- |")
    add(f"| item_names.json 原始 key | {raw_key_count} |")
    add(f"| 其中无 '.' 的物品 path | {plain_count} |")
    add(f"| 翻译变体归一化映射 | {dotted_mapped} |")
    add(f"| 非物品 key（已跳过） | {len(skipped_translation)} |")
    add(f"| config 索引文件数 | {config_files} |")
    add(f"| config 索引物品 id | {config_count} |")
    add(f"| **合并去重后待收集 id** | **{total_ids}** |")
    add(f"| **命中图标** | **{hit_count}（{hit_rate:.1f}%）** |")
    add(f"| 其中：同名贴图直接命中 | {direct_hits} |")
    add(f"| 其中：item/block 模型解析兜底命中 | {model_hits} |")
    add(f"| **缺失** | **{len(missing)}（{missing_rate:.1f}%）** |")
    add(f"| 合并后的物品模型 JSON 数 | {model_count} |")
    add(f"| 动画贴图（有 .png.mcmeta） | {animated_count} |")
    add(f"| 图标总大小 | {human_size(total_bytes)}（{hit_count} 个 PNG 文件） |")
    add(f"| CRC 元数据不符但 PNG 结构完整（已接受） | {len(crc_warnings)} |")
    add(f"| 失败 / 非法 id | {len(failures)} / {len(bad_ids)} |")
    add(f"| 耗时 | {elapsed:.1f} 秒 |")
    add("")
    add("命中来源分布（只列出含相关贴图的来源，按最终命中数降序）：")
    add("")
    add("| 来源 | 类型 | 提供候选贴图数 | 最终命中数 |")
    add("| --- | --- | ---: | ---: |")
    relevant_rows = [row for row in source_rows if row[3] or row[2]]
    for label, kind, tex_count, hit in relevant_rows:
        add(f"| `{label}` | {kind} | {tex_count} | {hit} |")
    empty_source_count = len(source_rows) - len(relevant_rows)
    if empty_source_count > 0:
        add("")
        add(f"> 另有 {empty_source_count} 个 mod jar 不含 `textures/item|block` 相关贴图（多为纯逻辑 mod），未列出。")
    add("")
    add("按类型统计：")
    add("")
    add("| 类型 | 命中数 |")
    add("| --- | ---: |")
    for kind in ("resourcepack", "mod", "client"):
        add(f"| {kind} | {hits_by_kind.get(kind, 0)} |")
    add("")
    add("## 二、数据源扫描说明")
    add("")
    add("- 优先级（低 → 高，后面的覆盖前面的）：客户端 jar → mods jar（按文件名排序）→ 已激活资源包（按 options.txt 顺序）。")
    add("- 同名贴图：同一来源内先出现者生效；跨来源按上述优先级覆盖。")
    for note in source_notes:
        add(f"- {note}")
    if inactive_packs:
        status = "已纳入（--include-inactive-packs）" if include_inactive else "已跳过（未激活）"
        add(f"- 未激活资源包{status}：" + ", ".join(f"`{p.name}`" for p in inactive_packs))
    else:
        add("- resourcepacks 目录中没有未激活的资源包。")
    add("")
    add("## 三、查找规则")
    add("")
    add("对每个物品 id（`<ns>:<path>`，缺省 ns=minecraft），按顺序查找：")
    add("")
    add("1. `assets/<ns>/textures/item/<path>.png`")
    add("2. `assets/<ns>/textures/block/<path>.png`")
    add("3. `assets/<ns>/textures/<path>.png`")
    add("4. 以上都没有时，解析 `assets/<ns>/models/item/<path>.json`（或 `models/block/<path>.json`）")
    add("   的 parent 链与 textures 引用，取第一个可用贴图（按钮/台阶/楼梯/栅栏/墙等方块物品在")
    add("   物品栏里其实是复用木板等共享贴图，只能靠模型解析拿到）。")
    add("")
    add("命中后原样拷贝到 `icons/<ns>/<path>.png`，不缩放、不合成。存在对应 `.png.mcmeta` 时标记 `animated=true`，")
    add("但仍保存原始 PNG（动画帧拆分 / 首帧提取留待后续需要时处理）。")
    add("")
    add("`icons.json` 结构：`{ \"<item id>\": { \"path\": \"icons/<ns>/<path>.png\", \"source\": ")
    add("\"client|mod:<jar>|resourcepack:<file>\", \"animated\": true/false, \"size\": [w, h] } }`。")
    add("")
    add("## 四、命中 / 缺失 / 失败")
    add("")
    add(f"- 命中：**{hit_count}** / {total_ids}（同名直接命中 {direct_hits} + 模型解析兜底 {model_hits}）")
    add(f"- 缺失：**{len(missing)}** / {total_ids}（{missing_rate:.1f}%）— 不做伪造，全部列入下方清单")
    if bad_ids:
        add(f"- 非法 / 跳过的 id：{len(bad_ids)} 个")
        for item in bad_ids[:20]:
            add(f"  - {item}")
    if failures:
        add(f"- 贴图读取 / 写入失败：{len(failures)} 个")
        for item in failures[:20]:
            add(f"  - {item}")
    if source_failures:
        add(f"- 数据源打开失败：{len(source_failures)} 个")
        for item in source_failures:
            add(f"  - {item}")
    if crc_warnings:
        add(f"- CRC 元数据不符但 PNG 结构完整（已接受）：{len(crc_warnings)} 个（仅列前 20）")
        for item in crc_warnings[:20]:
            add(f"  - {item}")
    add("")
    add("### 缺失物品（前 100，按 id 排序）")
    add("")
    if missing:
        for item_id in sorted(missing)[:100]:
            add(f"- `{item_id}`")
        if len(missing) > 100:
            add("")
            add(f"> 仅列出前 100 个，共缺失 {len(missing)} 个。完整缺失清单可用脚本再跑一次后由 `icons.json` 反查，")
            add("> 或在脚本里把 `sorted(missing)` 全量写盘（当前按任务要求只列前 100）。")
    else:
        add("（无缺失）")
    add("")
    add("## 五、已知限制")
    add("")
    add("- 先按\"同名贴图\"查找；找不到时再用 item/block 模型 JSON 的 textures 引用兜底。")
    add("  模型兜底只取\"第一个可用贴图\"（按 layer0/all/texture/side/... 优先级），而真实物品栏是 3D 多面渲染，")
    add("  所以按钮/台阶等图标会显示为木板贴图这类近似效果；对\"找物品图标\"用途足够。")
    add("- `builtin/entity` 类特殊渲染物品（部分箱子/床/告示牌/潜影盒变体等）如果模型里只有 `particle` 贴图，")
    add("  会退化为该 particle 贴图；仍拿不到贴图的主要是：`air`/`cave_air`/`void_air`、`fire`/`soul_fire`、")
    add("  `wall_sign`/`wall_hanging_sign`、`beetroots`/`carrots`/`potatoes`/`cocoa` 这类方块及其它非物品/旧别名，")
    add("  属预期（分别见缺失清单，共 77 个）。")
    add("- 动画贴图只保留原始 PNG（通常是第一帧/图集），不拆分帧、不生成 GIF；`animated` 字段已标注。")
    add("- 不处理 mod jar 内嵌套 jar（`META-INF/jars/*.jar`）和 zip 内资源包；当前实例无关紧要（含贴图的 mod 很少）。")
    add("- 资源包优先级按 `options.txt` 的 `resourcePacks` 顺序（越靠后优先级越高，与游戏内列表靠上=优先级更高一致）。")
    add("  注意：不同 mod 的 built-in 资源包之间只按 jar 文件名排序近似，与真实 mod 加载顺序可能有细微差别，")
    add("  但仅影响少量同名贴图的覆盖来源。")
    add("- 未激活资源包默认跳过；若希望强制纳入，使用 `--include-inactive-packs`。")
    add("- 少数第三方资源包（本实例的\"彩虹像素\"）zip 元数据/CRC 与 PNG 内容不一致，脚本会在 PNG 结构完整时")
    add("  容忍并接受该贴图（SUMMARY 上方已列出受影响清单），不会静默失败。")
    add("- 全部离线完成，不访问网络。")
    add("")
    add("## 六、给 Lead 的后续建议")
    add("")
    add("1. **GUI 优先直接用 MC 原生渲染**：游戏内用 `ItemStack` + `DrawContext.drawItem(...)` 渲染图标最省事，")
    add("   还能自动享受当前资源包/模组材质与动画，不需要引入这份外部 PNG 缓存。这份缓存更适合")
    add("   \"离线分析 / 网页或脚本展示 / 未来自绘图集 GUI / 单元测试\"。")
    add(f"2. **是否打包进 mod jar**：当前图标总量约 {human_size(total_bytes)}（{hit_count} 个文件）。")
    add("   若只是 GUI 用，建议**不要**打包（用 ItemStack 渲染）；若确实要打包，体积可接受，")
    add("   但注意资源包贴图版权，建议只打包 vanilla 部分或在构建时生成。")
    add("3. **需要更省空间的方案**：可继续加 `--atlas` 生成 1 张图集 + UV 映射 JSON（现在是逐文件拷贝）；")
    add("   或统一缩放到 16x16/32x32。需要的话我可以在 tools/ 里继续扩展，无需改模组源码。")
    mod_tex_sources = [row for row in source_rows if row[1] == "mod" and row[2] > 0]
    add(f"4. **模组物品图标**：本实例 config 索引里当前全部是 minecraft 命名空间；mods 里 {len(mod_tex_sources)} 个 jar")
    add("   含 item/block 贴图（多为 GUI/自带物品贴图）。扫描到模组容器后，`item_names.json` 之外的物品 id")
    add("   会从 config 索引自动合并进来，脚本无需改动。")
    add("5. **缓存刷新时机**：资源包/模组更新后重跑本脚本即可（幂等，会覆盖重建）；模组 jar 目录只读不改。")
    add(f"6. **动画贴图**：当前 {animated_count} 张图标带 `.mcmeta`（PNG 是纵向多帧拼图，如 16x64/16x512）。")
    add("   若要直接自绘 GUI 或做图集，建议后续加一个\"取第一帧\"选项（按 mcmeta 的 frame 尺寸裁剪第一帧），")
    add("   否则按 16x16 直接缩放显示会被压扁。需要的话我可以在 tools/ 里继续加，不动模组源码。")
    add("")
    add("---")
    add("")
    add(f"*由 `tools/IconCacheBuilder.py` 自动生成；本文件可安全删除/重建，不影响模组运行。*")
    add("")
    return "\n".join(lines)


if __name__ == "__main__":
    raise SystemExit(main())
