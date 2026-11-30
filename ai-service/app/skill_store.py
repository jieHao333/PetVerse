"""Skill 技能包存储（标准 Agent Skills 范式）。

每个技能是 `skills/<name>/SKILL.md`（YAML frontmatter + Markdown 正文，可附 scripts / references / assets），
`name` 为 hyphen-case 且兼作唯一标识与目录名；本模块只做包读写与格式校验，渐进式披露由运行时负责。
"""

import logging
import re
import shutil
from pathlib import Path
from typing import List, Optional

import yaml

from app.config import settings

logger = logging.getLogger(__name__)

# 技能名：hyphen-case（小写字母/数字，单个连字符分隔，不允许首尾或连续连字符）。
_NAME_RE = re.compile(r"^[a-z0-9]+(?:-[a-z0-9]+)*$")
_DESC_MAX = 1024
_BODY_MAX_LINES = 500
_CONTENT_MAX_CHARS = 20000
# 标准技能包允许的资源子目录。
_RESOURCE_DIRS = ("scripts", "references", "assets")


class SkillError(ValueError):
    """技能包格式 / 操作错误（消息可直接展示给管理员）"""


def _root() -> Path:
    return settings.skills_dir


def _validate_name(name: str) -> str:
    name = (name or "").strip()
    if not _NAME_RE.match(name):
        raise SkillError("技能名须为 hyphen-case（小写字母/数字/连字符，如 petcare-calc）")
    return name


def _skill_dir(name: str) -> Path:
    """技能目录路径（name 已经正则约束，不含路径分隔符，杜绝穿越）"""
    name = _validate_name(name)
    root = _root().resolve()
    target = (root / name).resolve()
    if not target.is_relative_to(root):
        raise SkillError("非法技能路径")
    return target


def validate_skill(data: dict) -> None:
    """校验技能包字段约束，任一不满足抛 `SkillError`（消息可直接展示）"""
    _validate_name(data.get("name", ""))
    desc = (data.get("description") or "").strip()
    if not desc:
        raise SkillError("description 不能为空（须说明做什么 + 何时触发）")
    if "\n" in desc or "\r" in desc:
        raise SkillError("description 必须为单行")
    if len(desc) > _DESC_MAX:
        raise SkillError(f"description 不能超过 {_DESC_MAX} 字符")
    content = (data.get("content") or "").strip()
    if not content:
        raise SkillError("技能正文不能为空")
    if len(content) > _CONTENT_MAX_CHARS:
        raise SkillError(f"技能正文不能超过 {_CONTENT_MAX_CHARS} 字符")
    if len(content.splitlines()) > _BODY_MAX_LINES:
        raise SkillError(f"技能正文不能超过 {_BODY_MAX_LINES} 行")


def _parse_skill_md(text: str) -> tuple[dict, str]:
    """拆解 SKILL.md 为 (frontmatter 字典, 正文)，缺少 frontmatter 或 YAML 非法时抛 `SkillError`"""
    lines = text.splitlines()
    if not lines or lines[0].strip() != "---":
        raise SkillError("SKILL.md 缺少 YAML frontmatter（首行须为 ---）")
    end = next((i for i in range(1, len(lines)) if lines[i].strip() == "---"), None)
    if end is None:
        raise SkillError("SKILL.md frontmatter 未闭合（缺少结束的 ---）")
    fm_text = "\n".join(lines[1:end])
    body = "\n".join(lines[end + 1:]).strip()
    try:
        meta = yaml.safe_load(fm_text) or {}
    except yaml.YAMLError as exc:
        raise SkillError(f"frontmatter YAML 解析失败：{exc}") from exc
    if not isinstance(meta, dict):
        raise SkillError("frontmatter 须为键值映射")
    return meta, body


def _render_skill_md(meta: dict, body: str) -> str:
    """渲染 SKILL.md（frontmatter + 正文），description 强制单行（width 放宽避免折行）"""
    fm = yaml.safe_dump(meta, allow_unicode=True, sort_keys=False,
                        default_flow_style=False, width=4096).strip()
    return f"---\n{fm}\n---\n\n{body.strip()}\n"


def _resources_of(skill_dir: Path) -> List[str]:
    """列出技能包内存在的标准资源子目录"""
    return [d for d in _RESOURCE_DIRS if (skill_dir / d).is_dir()]


def _to_dict(skill_dir: Path, include_content: bool) -> Optional[dict]:
    md = skill_dir / "SKILL.md"
    if not md.is_file():
        return None
    try:
        meta, body = _parse_skill_md(md.read_text(encoding="utf-8"))
    except (SkillError, OSError):
        logger.warning("跳过非法技能包: %s", skill_dir.name, exc_info=True)
        return None
    name = str(meta.get("name") or skill_dir.name)
    item = {
        "name": name,
        "description": str(meta.get("description") or ""),
        "enabled": bool(meta.get("enabled", True)),
        "bodyLines": len(body.splitlines()),
        "resources": _resources_of(skill_dir),
        "updateTime": int(md.stat().st_mtime),
    }
    if include_content:
        item["content"] = body
    return item


def list_skills() -> List[dict]:
    """全部技能包（含正文，管理页用，按名称排序）；根目录不存在时返回空列表"""
    root = _root()
    if not root.is_dir():
        return []
    items = []
    for child in sorted(root.iterdir()):
        if child.is_dir():
            item = _to_dict(child, include_content=True)
            if item:
                items.append(item)
    return items


def get_skill(name: str) -> Optional[dict]:
    """按名称取单个技能包（含正文与资源清单），不存在时返回 None，名称非法抛 `SkillError`"""
    return _to_dict(_skill_dir(name), include_content=True)


def create_skill(data: dict) -> dict:
    """新建技能包（写 `<name>/SKILL.md`），格式非法或名称已存在时抛 `SkillError`"""
    validate_skill(data)
    name = _validate_name(data["name"])
    skill_dir = _skill_dir(name)
    if skill_dir.exists():
        raise SkillError(f"技能「{name}」已存在")
    meta = {"name": name, "description": data["description"].strip(),
            "enabled": bool(data.get("enabled", True))}
    skill_dir.mkdir(parents=True)
    (skill_dir / "SKILL.md").write_text(_render_skill_md(meta, data["content"]), encoding="utf-8")
    logger.info("Skill 包已创建: %s", name)
    return get_skill(name)


def update_skill(name: str, data: dict) -> Optional[dict]:
    """整体更新技能包（含启停），改名时迁移目录；原技能不存在时返回 None"""
    validate_skill(data)
    old_dir = _skill_dir(name)
    if not (old_dir / "SKILL.md").is_file():
        return None
    new_name = _validate_name(data["name"])
    new_dir = _skill_dir(new_name)
    if new_name != name and new_dir.exists():
        raise SkillError(f"技能「{new_name}」已存在")
    meta = {"name": new_name, "description": data["description"].strip(),
            "enabled": bool(data.get("enabled", True))}
    if new_name != name:
        old_dir.rename(new_dir)
    (new_dir / "SKILL.md").write_text(_render_skill_md(meta, data["content"]), encoding="utf-8")
    logger.info("Skill 包已更新: %s%s", name, f" -> {new_name}" if new_name != name else "")
    return get_skill(new_name)


def delete_skill(name: str) -> bool:
    """删除技能包整目录（含资源），返回是否删掉了"""
    skill_dir = _skill_dir(name)
    if not skill_dir.is_dir():
        return False
    shutil.rmtree(skill_dir)
    logger.info("Skill 包已删除: %s", name)
    return True


def list_enabled_metadata() -> List[dict]:
    """启用中技能的元数据目录（name + description，不含正文），供运行时渐进式披露"""
    return [{"name": s["name"], "description": s["description"]}
            for s in list_skills() if s["enabled"]]


def load_body(name: str) -> Optional[str]:
    """按需加载技能正文；技能不存在、未启用或名称非法时返回 None"""
    try:
        item = _to_dict(_skill_dir(name), include_content=True)
    except SkillError:
        return None
    if not item or not item["enabled"]:
        return None
    return item["content"]