"""对象存储（阿里云 OSS）适配层。

把对话图片附件上传到 OSS 并回传公网地址（图片以 URL 交给视觉模型），
同时提供按 key 读回字节的能力，供服务端二次处理场景使用。
"""

import asyncio
import logging
import threading
import time
from typing import Optional
from uuid import uuid4

import oss2

from app.config import settings

logger = logging.getLogger(__name__)

# 所有 AI 附件统一放在该前缀下，便于按用户目录做权限校验与生命周期清理。
KEY_ROOT = "ai-chat"

# 上传重试次数：覆盖 OSS 偶发 5xx，再多会拖长用户等待（附件上传是对话的前置阻塞步骤）。
_UPLOAD_ATTEMPTS = 2


class OssError(Exception):
    """对象存储错误（配置缺失、上传失败），路由层据此返回 500 + 中文原因而非 400"""


# oss2.Bucket 内部持有连接池，构造一次复用；_lock 防止并发首次调用重复初始化。
_bucket_client: Optional[oss2.Bucket] = None
_lock = threading.Lock()


def configured() -> bool:
    """检查 OSS 四项必填配置是否齐备（endpoint / ak / sk / bucket）"""
    return bool(settings.OSS_ENDPOINT.strip() and settings.OSS_ACCESS_KEY_ID.strip()
                and settings.OSS_ACCESS_KEY_SECRET.strip() and settings.OSS_BUCKET_NAME.strip())


def chat_key(user_id: int, ext: str) -> str:
    """生成对话附件的对象 key。

    按 `{根}/{用户}/{日期}/{uuid}{后缀}` 组织：用户段用于越权校验，日期段便于按时间清理，uuid 保证不撞名。
    """
    return f"{KEY_ROOT}/{user_id}/{time.strftime('%Y%m%d')}/{uuid4().hex}{ext}"


def is_own_key(key: str, user_id: int) -> bool:
    """判断对象 key 是否落在该用户的命名空间内"""
    return bool(key) and key.startswith(f"{KEY_ROOT}/{user_id}/")


def _build_url(key: str) -> str:
    """拼出对象的公网访问地址；配置了 `OSS_DOMAIN` 时用自定义域名（CDN）"""
    domain = settings.OSS_DOMAIN.strip()
    if domain:
        return f"{domain.rstrip('/')}/{key}"
    # endpoint 可能带协议前缀，统一剥掉后自行拼 https，避免出现 https://https:// 这类错串。
    endpoint = settings.OSS_ENDPOINT.strip().replace("https://", "").replace("http://", "")
    return f"https://{settings.OSS_BUCKET_NAME}.{endpoint}/{key}"


def _bucket() -> oss2.Bucket:
    """获取（并按需创建）Bucket 客户端。

    配置不完整时抛 `OssError`，文案只说明暂不可用，缺失项写在日志里避免暴露部署细节。
    """
    global _bucket_client
    if _bucket_client is None:
        # 双重检查加锁：首次并发上传时只构造一个客户端。
        with _lock:
            if _bucket_client is None:
                if not configured():
                    # 排障信息只进日志：用户侧不该看到 .env / OSS_* 这类部署细节。
                    logger.error(
                        "附件存储未配置：请在 ai-service/.env 中填写 OSS_ENDPOINT / "
                        "OSS_ACCESS_KEY_ID / OSS_ACCESS_KEY_SECRET / OSS_BUCKET_NAME")
                    raise OssError("图片上传暂时不可用，请稍后再试，或先发送文字描述")
                auth = oss2.Auth(settings.OSS_ACCESS_KEY_ID, settings.OSS_ACCESS_KEY_SECRET)
                _bucket_client = oss2.Bucket(auth, settings.OSS_ENDPOINT, settings.OSS_BUCKET_NAME)
    return _bucket_client


async def upload(key: str, data: bytes, content_type: str) -> str:
    """上传对象并返回可访问 URL。

    `content_type` 为空时退化为 `application/octet-stream`；配置缺失或重试后仍失败抛 `OssError`。
    """
    bucket = _bucket()
    last_exc: Optional[Exception] = None
    for attempt in range(_UPLOAD_ATTEMPTS):
        try:
            # oss2 是同步 SDK，放线程池执行以免阻塞事件循环（附件最大 50MB，阻塞代价明显）。
            await asyncio.to_thread(
                bucket.put_object, key, data,
                headers={"Content-Type": content_type or "application/octet-stream"})
            return _build_url(key)
        except Exception as exc:
            last_exc = exc
            logger.warning("上传附件到 OSS 失败（第 %s/%s 次）: key=%s",
                           attempt + 1, _UPLOAD_ATTEMPTS, key, exc_info=True)
            # 递增退避：第 1 次失败等 0.3s，给对端一点恢复时间再试。
            if attempt + 1 < _UPLOAD_ATTEMPTS:
                await asyncio.sleep(0.3 * (attempt + 1))
    raise OssError("附件上传失败，请稍后再试") from last_exc


async def get_bytes(key: str) -> Optional[bytes]:
    """按 key 读回对象字节；读取失败返回 None 由调用方降级，不抛错"""
    try:
        bucket = _bucket()
        return await asyncio.to_thread(lambda: bucket.get_object(key).read())
    except Exception:
        logger.warning("读取 OSS 附件失败（降级为文字占位）: key=%s", key, exc_info=True)
        return None
