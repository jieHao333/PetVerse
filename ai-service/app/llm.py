"""LLM / Embedding 客户端封装，提供流式对话、纯文本与结构化输出三种调用方式。

客户端按 `app.model_registry` 解析的当前生效模型惰性创建（支持 OpenAI 兼容与 Anthropic 协议），本模块只做调用面；结构化输出对两种协议走同一实现。
"""

import asyncio
import logging
from typing import AsyncIterator, List, Optional, Type

from langchain_core.messages import AnyMessage, HumanMessage, SystemMessage
from pydantic import BaseModel

from app import model_registry
from app.config import settings

logger = logging.getLogger(__name__)

# Embedding 仍是「首次使用时创建」的进程级单例：向量维度与已有知识库绑定，不随模型切换，因此继续读 `.env`。
_embeddings = None


async def get_client():
    """获取对话模型客户端（配置变化时自动重建），必须为流式，否则首字延迟等于整段生成"""
    return await model_registry.chat_client()


async def get_vision_client():
    """获取视觉模型客户端：当前模型自带视觉能力时与对话模型同一个，否则用 `.env` 单独配置的视觉模型（老部署兼容）"""
    return await model_registry.vision_client()


def get_embeddings():
    """获取并缓存 Embedding 客户端，向量维度由 `EMBEDDING_DIM` 指定"""
    global _embeddings
    if _embeddings is None:
        from langchain_openai import OpenAIEmbeddings

        _embeddings = OpenAIEmbeddings(
            base_url=settings.EMBEDDING_BASE_URL,
            api_key=settings.EMBEDDING_API_KEY,
            model=settings.EMBEDDING_MODEL,
            dimensions=settings.EMBEDDING_DIM,
            # 关闭客户端侧的 token 长度预检：部分 OpenAI 兼容服务商不返回模型上下文长度，开启校验会直接报错。
            check_embedding_ctx_length=False,
        )
    return _embeddings


async def stream_chat(messages: List[AnyMessage]) -> AsyncIterator[str]:
    """流式调用对话模型，逐块产出增量文本（空片段已过滤），SDK 异常原样透传"""
    async for chunk in (await get_client()).astream(messages):
        text = chunk.text
        if text:
            yield text


async def ainvoke_text(system_prompt: str, user_prompt: str,
                       temperature: Optional[float] = None,
                       max_tokens: Optional[int] = None) -> str:
    """一次性取回完整文本（非流式），用于摘要、改写等中间步骤；`temperature` / `max_tokens` 为 None 时沿用全局配置"""
    # 一次性取全文不走流式：省掉 SSE 开销，也避开部分网关流式分片组装的问题
    llm = await model_registry.oneshot_client()
    # 仅在需要覆盖时才 bind，避免无谓地克隆一份 Runnable 配置。
    if temperature is not None or max_tokens is not None:
        llm = llm.bind(temperature=temperature if temperature is not None else settings.LLM_TEMPERATURE,
                       max_tokens=max_tokens or settings.LLM_MAX_TOKENS)
    resp = await llm.ainvoke([
        SystemMessage(content=system_prompt),
        HumanMessage(content=user_prompt),
    ])
    return resp.text


# 结构化输出统一走非流式客户端：部分 Anthropic 兼容网关的流式工具调用分片组装有缺陷，会返回空工具参数；schema 里的长 ID 一律用字符串，避免雪花号经网关重编码改值。

_STRUCTURED_METHODS = ("function_calling", "json_schema")


def _is_empty_result(result: BaseModel) -> bool:
    """结构化结果是否为空壳，空壳不算成功（如 `RecommendResult(items=[], summary='')` 说明模型或网关没把内容传回）"""
    try:
        return not result.model_dump(exclude_defaults=True)
    except Exception:
        return False


def _raw_digest(raw: AnyMessage) -> str:
    """把原始响应压成一行诊断信息（仅在结构化输出异常时记录日志）"""
    if raw is None:
        return "raw=None"
    meta = getattr(raw, "response_metadata", {}) or {}
    content = getattr(raw, "content", "")
    if isinstance(content, list):
        kinds = [b.get("type") if isinstance(b, dict) else type(b).__name__ for b in content]
        content_text = f"blocks={kinds} detail={str(content)[:400]}"
    else:
        content_text = str(content)[:400]
    tool_calls = getattr(raw, "tool_calls", None) or []
    return (f"stop_reason={meta.get('stop_reason')} tool_calls={len(tool_calls)} "
            f"{content_text}")


async def astructured_invoke(schema: Type[BaseModel], system_prompt: str,
                             user_prompt: str) -> BaseModel:
    """让模型按给定 schema 输出结构化结果，字段 `description` 直接影响抽取质量。

    依次尝试 `function_calling`、`json_schema`；全失败抛最后一次异常，方式未报错但结果为空则记原始响应便于定位网关。
    """
    llm = await model_registry.oneshot_client()
    messages = [
        SystemMessage(content=system_prompt),
        HumanMessage(content=user_prompt),
    ]
    last_error: Optional[Exception] = None
    for method in _STRUCTURED_METHODS:
        try:
            # include_raw：失败或空壳时能拿到原始响应，便于区分网关问题与模型问题
            client = llm.with_structured_output(schema, method=method, include_raw=True)
            out = await client.ainvoke(messages)
            parsed, parse_error = out.get("parsed"), out.get("parsing_error")
            if parse_error is not None:
                last_error = parse_error
                logger.warning("结构化输出（%s）解析失败，原始响应：%s",
                               method, _raw_digest(out.get("raw")))
            elif parsed is None or _is_empty_result(parsed):
                last_error = RuntimeError(f"结构化输出未包含任何有效字段（{method}）")
                logger.warning("结构化输出（%s）结果为空，原始响应：%s",
                               method, _raw_digest(out.get("raw")))
            else:
                return parsed
        except Exception as exc:
            last_error = exc
            logger.warning("结构化输出（%s）调用失败：%s", method, str(exc)[:200])
    raise last_error or RuntimeError("结构化输出失败：模型未返回有效结果")


# 模拟回复语料：面向终端用户，绝不能出现「模拟模式 / 未配置 / API Key / 管理页」这类部署信息。
_MOCK_REPLIES = [
    "关于{name}的情况，建议先从精神、食欲和排泄三方面观察：如果只是偶发的轻微变化，"
    "可以先调整喂养方式并观察一两天；如果持续或加重，建议尽快联系宠物医生。",
    "宠物出现食欲下降或精神不振时，先记录症状持续了多久，有没有伴随呕吐、腹泻或发热，"
    "这些信息对医生判断很有帮助。期间保证饮水，不要自行喂人用药。",
    "关于{name}的喂养，建议按年龄阶段选择对应的主粮，定时定量，保证充足饮水；"
    "换粮时用一周左右逐步过渡，能减少肠胃不适。",
    "日常护理上，建议按周期做体内外驱虫和疫苗接种，保持环境清洁通风，"
    "并留意体重与毛发状态的变化，有异常及时就医。",
    "行为习惯的养成需要耐心，建议用及时奖励的正向引导代替呵斥；"
    "每次训练控制在五到十分钟，时间过长反而容易让宠物失去兴趣。",
    "如果{name}出现呕吐或腹泻，可以先短暂禁食观察并保证饮水；"
    "一旦出现精神差、便血或持续呕吐，请尽快带去宠物医院检查。",
]


async def mock_stream(message: str, pet_name: str = "") -> AsyncIterator[str]:
    """产出模拟回复流，行为与真实流式接口一致；按输入长度稳定选一条，`pet_name` 替换回复里的 `{name}` 占位"""
    name = (pet_name or "").strip() or "你的宠物"
    reply = _MOCK_REPLIES[len(message.strip()) % len(_MOCK_REPLIES)].format(name=name)

    # 片段长度在 2~4 之间轮换并夹带 sleep，模拟网络抖动；固定长度会让前端看起来像假数据。
    pos = 0
    while pos < len(reply):
        size = 2 + ((pos // 2) % 3)
        yield reply[pos:pos + size]
        pos += size
        await asyncio.sleep(0.05)
