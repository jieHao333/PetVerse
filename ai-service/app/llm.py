"""LLM / Embedding 客户端封装。

把 LangChain 的模型客户端收敛为「按需创建 + 进程内复用」的几个惰性单例，并在其上提供
三类调用方式——流式对话、纯文本调用、结构化（Pydantic）输出；结构化输出对 OpenAI 兼容
与 Anthropic 两种协议走同一套实现，不依赖各服务商对工具调用 / JSON Schema 的支持程度。

对话 / 视觉客户端不再直接读 ``settings.LLM_*``：管理员可以在「AI 扩展 → 模型」页配置并
热切换模型（含 OpenAI 兼容与 Anthropic 两种协议），具体解析与缓存由
``app.model_registry`` 负责，本模块只做调用面。
"""

import asyncio
import logging
from typing import AsyncIterator, List, Optional, Type

from langchain_core.messages import AnyMessage, HumanMessage, SystemMessage
from pydantic import BaseModel

from app import model_registry
from app.config import settings

logger = logging.getLogger(__name__)

# Embedding 仍是「首次使用时创建」的进程级单例：它不在模型切换范围内（向量维度与已有
# 知识库绑定，换模型需要重建索引），因此继续读 ``.env``。
_embeddings = None


async def get_client():
    """获取对话模型客户端（按当前生效模型解析，配置变化时自动重建）。

    Returns:
        ``langchain_openai.ChatOpenAI`` 或 ``langchain_anthropic.ChatAnthropic``。
        ``streaming=True`` 是硬性要求——对话链路以 SSE 逐字下发，走非流式接口会导致
        首字延迟等于整段生成时间。

    Raises:
        ImportError: 对应协议的 SDK 未安装时抛出。
    """
    return await model_registry.chat_client()


async def get_vision_client():
    """获取视觉模型客户端。

    当前模型自带视觉能力时与对话模型是同一个客户端；否则使用 ``.env`` 里单独配置的
    视觉模型（老部署兼容）。

    Returns:
        LangChain 聊天模型实例。

    Raises:
        ImportError: 未安装对应 SDK 时抛出。
        RuntimeError: 既没有视觉模型也没有兜底配置时抛出。
    """
    return await model_registry.vision_client()


def get_embeddings():
    """获取（并缓存）Embedding 客户端。

    Returns:
        ``OpenAIEmbeddings`` 实例，向量维度由 ``EMBEDDING_DIM`` 指定。

    Raises:
        ImportError: 未安装 ``langchain-openai`` 时抛出。
    """
    global _embeddings
    if _embeddings is None:
        from langchain_openai import OpenAIEmbeddings

        _embeddings = OpenAIEmbeddings(
            base_url=settings.EMBEDDING_BASE_URL,
            api_key=settings.EMBEDDING_API_KEY,
            model=settings.EMBEDDING_MODEL,
            dimensions=settings.EMBEDDING_DIM,
            # 关闭客户端侧的 token 长度预检：部分 OpenAI 兼容服务商不返回模型上下文长度，
            # 开启校验会直接报错；真实超长由服务端返回错误处理。
            check_embedding_ctx_length=False,
        )
    return _embeddings


async def stream_chat(messages: List[AnyMessage]) -> AsyncIterator[str]:
    """流式调用对话模型，逐块产出新增文本。

    Args:
        messages: 完整的消息序列（System / Human / AI），由调用方负责裁剪历史窗口。

    Yields:
        str: 模型增量输出的文本片段；空片段（仅工具调用或思考标记）已被过滤。

    Raises:
        Exception: 透传底层 SDK 异常（超时、鉴权失败、限流），由调用方决定重试或降级。
    """
    async for chunk in (await get_client()).astream(messages):
        text = chunk.text
        if text:
            yield text


async def ainvoke_text(system_prompt: str, user_prompt: str,
                       temperature: Optional[float] = None,
                       max_tokens: Optional[int] = None) -> str:
    """一次性取回完整文本（非流式），用于摘要、改写等中间步骤。

    Args:
        temperature: 临时覆盖全局温度；None 表示沿用 ``settings.LLM_TEMPERATURE``。
        max_tokens: 临时覆盖全局长度上限；None 表示沿用 ``settings.LLM_MAX_TOKENS``。

    Returns:
        模型输出的纯文本。

    Raises:
        Exception: 透传底层 SDK 异常。
    """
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


# ── 结构化输出：OpenAI 兼容与 Anthropic 统一使用 LangChain 的实现 ──
# 关键点：结构化调用直接用非流式客户端（oneshot_client），不复用对话的流式客户端。
# 部分 Anthropic 兼容网关对流式工具调用分片（input_json_delta）组装有缺陷，会返回
# 200 但工具参数为空；非流式请求拿到的完整响应没有这个问题（官方 DeepSeek 亦同）。
# 方式顺序：function_calling → json_schema，都是 with_structured_output 的原生能力；
# 结果为空时记录原始响应（stop_reason / content blocks / tool_calls），便于定位网关问题。
# 另外：schema 里的长 ID 字段一律用字符串（如 RecommendItem.id），避免 19 位雪花号
# 以 JSON 数字形态经过网关时被按 float64 重编码而改值。

_STRUCTURED_METHODS = ("function_calling", "json_schema")


def _is_empty_result(result: BaseModel) -> bool:
    """结构化结果是否为空壳（所有字段都还是默认值）。

    空壳不是成功：如 RecommendResult(items=[], summary='') 说明模型/网关没把内容传回来。
    """
    try:
        return not result.model_dump(exclude_defaults=True)
    except Exception:
        return False


def _raw_digest(raw: AnyMessage) -> str:
    """把原始响应压成一行诊断信息（仅在结构化输出异常时记录日志）。"""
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
    """让模型按给定 schema 输出结构化结果（两种协议同一实现）。

    Args:
        schema: 目标 Pydantic 模型（其 ``Field(description=...)`` 会随 schema 一起下发，
            因此字段描述写得好不好直接决定抽取质量）。

    Returns:
        已校验的 ``schema`` 实例。

    Raises:
        Exception: 所有方式都失败时，抛出最后一次遇到的异常（保留原始错误便于定位）。
        RuntimeError: 各方式都未报错但也没返回有效结果。
    """
    llm = await model_registry.oneshot_client()
    messages = [
        SystemMessage(content=system_prompt),
        HumanMessage(content=user_prompt),
    ]
    last_error: Optional[Exception] = None
    for method in _STRUCTURED_METHODS:
        try:
            # include_raw：失败/空壳时能拿到原始响应，直接定位是网关还是模型的问题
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


# 模拟回复语料：覆盖健康、喂养、行为、就医四类常见问法，让前端在无 Key 环境下
# 也能看到接近真实的流式效果与排版。
#
# 面向的是**终端用户**，不是管理员：这里绝不能出现「模拟模式 / 未配置 / API Key /
# 管理页 / 模型供应商」这类部署与运维信息——模型切换是管理端能力，普通用户不该知道，
# 也不该因为后台没配好而看到技术细节。拿不到模型时就给通用、保守的养护建议。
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
    """产出模拟回复流，行为与真实流式接口保持一致。

    Args:
        message: 用户输入，用于按长度稳定地挑选一条回复（同一问题重复提问结果一致）。
        pet_name: 宠物名，用于替换回复里的 ``{name}`` 占位。

    Yields:
        str: 长度为 2~4 个字符的文本片段，模拟逐字输出。

    Raises:
        asyncio.CancelledError: 客户端断开时由调用方取消，属正常收尾路径。
    """
    name = (pet_name or "").strip() or "你的宠物"
    reply = _MOCK_REPLIES[len(message.strip()) % len(_MOCK_REPLIES)].format(name=name)

    # 片段长度在 2~4 之间轮换并夹带 sleep，模拟网络抖动；固定长度会让前端看起来像假数据。
    pos = 0
    while pos < len(reply):
        size = 2 + ((pos // 2) % 3)
        yield reply[pos:pos + size]
        pos += size
        await asyncio.sleep(0.05)
