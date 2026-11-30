"""对话图片附件处理：类型识别、限流上传与提示词描述。

对话只支持文本 + 图片，不做服务端二次处理；模型看不了图时生成一句文字说明引导用户补充描述。
"""

import logging
from pathlib import Path
from typing import Optional

from app import oss
from app.config import settings

logger = logging.getLogger(__name__)

KIND_IMAGE = "image"

# MIME 缺失或不规范时（部分客户端会传 application/octet-stream）退化为按后缀判断。
_KIND_BY_EXT = {
    ".jpg": KIND_IMAGE, ".jpeg": KIND_IMAGE, ".png": KIND_IMAGE,
    ".webp": KIND_IMAGE, ".gif": KIND_IMAGE, ".bmp": KIND_IMAGE,
}

# 图片 MIME 白名单：不用 image/* 前缀判断，否则可携带脚本的 svg 等格式也会被放进来。
_IMAGE_MIMES = {
    "image/jpeg", "image/png", "image/webp", "image/gif", "image/bmp",
}


class UploadError(Exception):
    """附件不符合要求（类型不支持、大小超限）；属于用户输入问题，路由层返回 400 并原样告知原因"""


def detect_kind(mime: str, filename: str) -> Optional[str]:
    """识别附件类型；不是受支持的图片格式时返回 None"""
    major = (mime or "").split(";")[0].strip().lower()
    if major in _IMAGE_MIMES:
        return KIND_IMAGE
    ext = Path(filename or "").suffix.lower()
    kind = _KIND_BY_EXT.get(ext)
    if kind:
        return kind
    # 明确是图片但不在白名单（如 svg / tiff）：拒绝，避免误放到 OSS 后浏览器渲染异常。
    return None


def size_limit(kind: str) -> int:
    """取该类附件的大小上限（字节），未知类型返回 0 即不允许上传"""
    mb = {KIND_IMAGE: settings.MEDIA_MAX_IMAGE_MB}.get(kind, 0)
    return mb * 1024 * 1024


def kind_label(kind: str) -> str:
    """把附件类型转成中文名，用于错误提示"""
    return {KIND_IMAGE: "图片"}.get(kind, "附件")


async def save_upload(file_name: str, content_type: str, read_bytes, user_id: int) -> dict:
    """边读边校验大小并落 OSS，返回 `{type, url, key, mime, name, size}` 附件字典。

    类型不是图片或超过大小上限抛 `UploadError`，OSS 未配置或上传失败抛 `oss.OssError`。
    """
    kind = detect_kind(content_type, file_name)
    if kind is None:
        raise UploadError("仅支持上传图片（jpg / png / webp / gif / bmp）")

    limit = size_limit(kind)
    # 后缀截断到 8 字符：防止构造超长后缀拼出异常 key。
    ext = Path(file_name or "").suffix.lower()[:8]
    mime = (content_type or "").split(";")[0].strip().lower()
    if mime not in _IMAGE_MIMES:
        # content_type 缺失或与后缀冲突时以后缀为准，否则 OSS 上的错误 Content-Type 会让浏览器预览失败。
        mime = ""

    buffered = bytearray()
    chunk = await read_bytes()
    while chunk:
        buffered.extend(chunk)
        # 提前在累计阶段判超限，避免把大文件完整读进内存后才拒绝。
        if len(buffered) > limit:
            raise UploadError(f"{kind_label(kind)}超过 {limit // (1024 * 1024)}MB 大小限制")
        chunk = await read_bytes()

    key = oss.chat_key(user_id, ext)
    # MIME 缺失时按后缀补一个：OSS 上的 Content-Type 决定浏览器是预览还是下载。
    url = await oss.upload(key, bytes(buffered), mime or mime_by_ext(ext))
    return {"type": kind, "url": url, "key": key, "mime": mime,
            "name": file_name or key.rsplit("/", 1)[-1], "size": len(buffered)}


def mime_by_ext(ext: str) -> str:
    """按后缀推断图片 MIME 类型，未知后缀返回 `application/octet-stream`"""
    return {
        ".jpg": "image/jpeg", ".jpeg": "image/jpeg", ".png": "image/png",
        ".webp": "image/webp", ".gif": "image/gif", ".bmp": "image/bmp",
    }.get(ext, "application/octet-stream")


def attachment_summary(attachments: list) -> str:
    """概括附件构成，形如「用户发送了 2 张图片」。

    用作纯附件消息的会话标题 / 历史文案，也拼进 Prompt 让模型知道图片数量；无附件返回空串。
    """
    if not attachments:
        return ""
    count = sum(1 for att in attachments if (att.get("type") or KIND_IMAGE) == KIND_IMAGE)
    if not count:
        return f"用户发送了 {len(attachments)} 个附件"
    return f"用户发送了 {count} 张图片"


def describe_for_prompt(attachments: list, vision_ready: bool) -> str:
    """生成「当前模型看不了这些图」的说明，让模型引导用户补充信息。

    只在视觉能力缺失时输出，否则会与多模态内容块重复；无需说明时返回空串。
    """
    if vision_ready:
        return ""
    lines: list = []
    for att in attachments:
        if (att.get("type") or KIND_IMAGE) != KIND_IMAGE:
            continue
        name = att.get("name") or "未命名"
        # 明确告诉模型「你看不到」而不是让它猜：否则它会基于文件名编造图片内容。
        lines.append(f"- 用户上传了图片「{name}」，但当前对话模型暂不支持看图，"
                     "请引导用户用文字描述照片内容（如症状、部位、外观等）。")
    return "\n".join(lines)
