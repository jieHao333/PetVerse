"""养宠顾问对话的自主 AgentLoop：prepare → agent ⇄ act，预算耗尽走 conclude，最后 finalize。

是否调工具、调哪个、调几次由模型在 `agent` 节点里自行判断，其余节点只准备上下文、执行工具与收口；
降级：记忆读失败本轮不注入，工具参数错误由 ToolNode 回填给模型纠正，知识检索不可用抛 `RagUnavailable`。
"""

import logging
from typing import Any, Dict, List, Optional, Sequence
from uuid import uuid4

from langchain_core.messages import AIMessage, AnyMessage, SystemMessage, ToolMessage
from langchain_core.runnables import RunnableConfig
from langgraph.graph import END, START, StateGraph
from langgraph.prebuilt import ToolNode

from app import checkpoint, memstore, model_registry
from app.agent.extensions import get_skills_prompt
from app.agent.policy import classify_hints, repair_dangling_tool_calls, trim_history
from app.agent.prompt import build_agent_prompt
from app.agent.state import AgentState, initial_state
from app.agent.tools import ToolContext, build_tools_async, enabled_groups, has_write_tools
from app.config import settings
from app.kb import search as kb_search
from app.llm import get_client, get_vision_client
from app.media import KIND_IMAGE
from app.schemas import PetInfo

logger = logging.getLogger(__name__)

# 图与 `initial_state` 一并导出，调用方不必再记状态定义在哪个模块。
__all__ = ["approval_available", "get_chat_agent", "initial_state", "preview_knowledge", "should_act"]

# 节点名集中定义：路由层按节点名过滤流式 token 与引用更新，改名必须同步 chat.py。
NODE_PREPARE = "prepare"
NODE_AGENT = "agent"
NODE_ACT = "act"
NODE_CONCLUDE = "conclude"
NODE_FINALIZE = "finalize"

# 收口指令必须显式禁止再调工具，否则模型会继续返回 tool_calls，而历史里没有对应 ToolMessage，接口判非法。
_CONCLUDE_HINT = ("\n\n【重要】本轮工具调用次数已达上限，禁止再发起任何工具调用，"
                  "请直接基于当前已有信息给出最终答复；信息不足时如实说明，不要编造。")

# 预算耗尽时补写的工具结果文案（模型可见，需说明「未执行」而不是「失败」）。
_SKIPPED_TOOL_NOTE = "本轮工具调用次数已达上限，该调用未执行。请基于已有信息作答。"


def _pet_info(state: AgentState) -> PetInfo:
    """从状态还原宠物档案，字段非法时退化为空档案。"""
    try:
        return PetInfo(**(state.get("pet") or {}))
    except Exception:
        logger.warning("宠物档案解析失败，按空档案处理", exc_info=True)
        return PetInfo()


def _last_ai_message(messages: Sequence[AnyMessage]) -> Optional[AIMessage]:
    """取最近一条 AI 消息，没有时返回 None。"""
    for msg in reversed(list(messages or [])):
        if isinstance(msg, AIMessage):
            return msg
    return None


async def _recall_memory(state: AgentState, config: RunnableConfig) -> str:
    """召回「用户级 + 当前宠物级」长期记忆，每行一条。

    `config` 必须携带编译期注入的 `store`；未开启记忆或读取失败时返回空串。
    """
    if not settings.MEMORY_ENABLED:
        return ""
    store = (config or {}).get("store") if isinstance(config, dict) else None
    if store is None:
        return ""

    pet_dict = state.get("pet") or {}
    pet_id = pet_dict.get("id") or 0
    pet_name = (pet_dict.get("name") or "").strip()
    user_id = state.get("user_id", 0)

    lines: List[str] = []
    try:
        # 先用户级再宠物级：用户偏好通常比单只宠物的细节更「全局」，放前面更醒目。
        for ns, label in (
            (memstore.user_ns(user_id), "用户"),
            (memstore.pet_ns(user_id, pet_id), pet_name or "宠物"),
        ):
            items = await store.asearch(ns, limit=settings.MEMORY_MAX_ITEMS)
            for item in items:
                content = str((item.value or {}).get("content", "")).strip()
                if content:
                    lines.append(f"- [{label}] {content}")
                # 两级共享同一个总量上限：避免记忆过多把档案与知识挤出上下文窗口。
                if len(lines) >= settings.MEMORY_MAX_ITEMS:
                    break
            if len(lines) >= settings.MEMORY_MAX_ITEMS:
                break
    except Exception:
        logger.warning("读取长期记忆失败，本轮不注入长期记忆", exc_info=True)
        return ""
    return "\n".join(lines)


def _has_image(attachments: Sequence[Dict[str, Any]]) -> bool:
    """判断本轮是否带可识别的图片（至少一张带 URL 的图片）。"""
    for att in attachments or []:
        if att.get("type") == KIND_IMAGE and (att.get("url") or "").strip():
            return True
    return False


async def prepare(state: AgentState, config: RunnableConfig) -> Dict[str, Any]:
    """上下文准备节点：组装档案、长期记忆、医疗护栏与系统提示，不调用模型。

    只准备每轮必然需要的上下文，不预取知识检索；视觉模型通常不支持工具调用，图片轮次改为预检索 + 单轮直答，
    预检索失败向上抛 `RagUnavailable`，由路由层转 error 帧。
    """
    query = (state.get("query") or "").strip()
    pet = _pet_info(state)
    memory_text = await _recall_memory(state, config)
    # 管理员配置的技能指令（带进程内缓存，读失败降级为空串，不阻断对话）。
    skills_text = await get_skills_prompt()
    medical, needs_evidence = classify_hints(query)

    attachments = state.get("attachments") or []
    # 看图能力取决于「当前生效模型」是否带视觉能力（可在管理页切换），因此必须异步判定。
    vision = _has_image(attachments) and await model_registry.vision_ready()

    knowledge: List[dict] = []
    knowledge_text = ""
    if vision and settings.RAG_ENABLED and query:
        # 视觉轮次不绑工具，知识只能提前取好；检索失败照旧向上抛（与文本轮次同语义）。
        hits = await kb_search.retrieve(query, pet_species=pet.species or [])
        knowledge = hits or []
        knowledge_text = kb_search.format_context(knowledge)

    # 提示词的能力描述必须与实际绑定的工具一致，否则模型会去调一个不存在的工具。
    groups = enabled_groups()
    system_prompt = build_agent_prompt(
        pet,
        memory_context=memory_text,
        knowledge_context=knowledge_text,
        skills_context=skills_text,
        medical=medical,
        needs_evidence=needs_evidence,
        tools_enabled=not vision,
        write_actions=has_write_tools(groups) and not vision,
        publish_action="publish" in groups and not vision,
        max_steps=settings.AGENT_MAX_STEPS,
    )
    logger.info(
        "Agent 上下文就绪: user_id=%s vision=%s medical=%s needs_evidence=%s memory_lines=%s",
        state.get("user_id", 0), vision, medical, needs_evidence,
        len(memory_text.splitlines()) if memory_text else 0,
    )
    return {
        "pet": pet.model_dump(),
        "memory_text": memory_text,
        "medical": medical,
        "needs_evidence": needs_evidence,
        "vision": vision,
        "system_prompt": system_prompt,
        "knowledge": knowledge,
        "step": 0,
        # 审批靠 checkpointer 保存现场；图若编译成无记忆模式，敏感工具必须拒绝执行。
        "approval_available": approval_available(),
    }


async def _model_for(state: AgentState):
    """按本轮是否多模态选择模型客户端，视觉轮次取视觉模型。

    视觉轮次没有可用的视觉模型时抛 `RuntimeError`，对应协议的 SDK 未安装时抛 `ImportError`。
    """
    return await get_vision_client() if state.get("vision") else await get_client()


async def call_model(state: AgentState, config: RunnableConfig) -> Dict[str, Any]:
    """模型节点：把决策权交给模型，由它选择继续调工具或给出最终答复。

    送模型前先裁剪历史并补齐中断留下的半截工具调用；mock 模式不跑图，这里仅作防御。
    """
    if settings.is_mock:
        # mock 模式不跑图（路由层直接走模拟流），这里仅作防御。
        return {"messages": []}

    history = trim_history(state.get("messages") or [], settings.HISTORY_MAX_MESSAGES)
    # 用户中止可能留下「AI 请求了工具但没有结果」的半截调用，送模型前补齐。
    history = repair_dangling_tool_calls(history)
    messages: List[AnyMessage] = [SystemMessage(content=state.get("system_prompt") or "")]
    messages.extend(history)

    model = await _model_for(state)
    if not state.get("vision"):
        tools = await build_tools_async(ToolContext(user_id=state.get("user_id", 0)))
        if tools:
            model = model.bind_tools(tools)

    resp = await model.ainvoke(messages)
    tool_names = [tc.get("name") for tc in (getattr(resp, "tool_calls", None) or [])]
    if tool_names:
        logger.info("Agent 决定调用工具: %s", tool_names)
    else:
        logger.info("Agent 决定直接作答（长度 %s）", len(resp.text or ""))
    return {"messages": [resp]}


def _tool_error_message(exc: Exception) -> str:
    """把工具异常改写成回填给模型的简短说明，避免异常原文里的内部细节被复述给用户。

    参数校验错误来自工具 schema、不含内部信息，保留给模型自我纠正；`RagUnavailable` 原样上抛，
    知识问答宁可整轮明确失败，也不让模型拿着「检索不可用」继续编答案。
    """
    if isinstance(exc, kb_search.RagUnavailable):
        raise exc
    # 参数校验错误的报文来自工具 schema，不包含内部信息，保留给模型自我纠正。
    from langgraph.prebuilt.tool_node import ToolInvocationError

    if isinstance(exc, ToolInvocationError):
        return f"工具参数不合法：{exc}"
    # 原始报文与堆栈留在服务端日志里（管理员排障用），不进模型上下文。
    logger.warning("工具执行失败: %s: %s", type(exc).__name__, exc, exc_info=exc)
    return "工具执行失败，请基于已有信息作答；无法完成时如实说明，不要编造结果。"


async def run_tools(state: AgentState, config: RunnableConfig) -> Dict[str, Any]:
    """工具执行节点，用官方 `ToolNode` 处理并行调用、参数校验回填与状态注入。

    异常文案由 `_tool_error_message` 统一改写；带 `response_format="content_and_artifact"` 的工具
    把结构化命中放在 `artifact` 里，本节点收集到 `knowledge` 通道，供路由层推送引用面板。
    """
    step = int(state.get("step") or 0) + 1
    tools = await build_tools_async(ToolContext(user_id=state.get("user_id", 0)))
    if not tools:
        # 理论上不会发生（没有工具时模型不会返回 tool_calls），防御性收口，避免死循环。
        logger.warning("收到工具调用但无可用工具，跳过执行")
        return {"step": step}

    node = ToolNode(tools, handle_tool_errors=_tool_error_message)
    result = await node.ainvoke(dict(state), config)
    produced: List[AnyMessage] = list(result.get("messages") or [])

    refs: List[dict] = []
    for msg in produced:
        artifact = getattr(msg, "artifact", None)
        if isinstance(artifact, list):
            refs.extend(item for item in artifact if isinstance(item, dict))

    logger.info("工具执行完成: step=%s 结果条数=%s 新增引用=%s", step, len(produced), len(refs))
    return {"messages": produced, "knowledge": refs, "step": step}


def _pending_tool_calls(state: AgentState) -> List[dict]:
    """取出已请求但尚未执行的工具调用，没有时返回空列表。"""
    last = _last_ai_message(state.get("messages") or [])
    if last is None:
        return []
    return list(getattr(last, "tool_calls", None) or [])


async def conclude(state: AgentState, config: RunnableConfig) -> Dict[str, Any]:
    """预算耗尽时的强制收口节点。

    模型可能一直想调工具；到上限后直接丢掉「有 tool_calls 却没有 ToolMessage」的历史会让接口报 400，
    因此先为每个未执行调用补一条说明性 ToolMessage，再不绑工具地要一次最终答复。
    """
    pending = _pending_tool_calls(state)
    patches = [
        ToolMessage(
            content=_SKIPPED_TOOL_NOTE,
            # tool_call_id 必须回填原 id，否则历史不合法；异常数据用随机 id 兜底。
            tool_call_id=str(tc.get("id") or uuid4().hex),
            name=str(tc.get("name") or "tool"),
        )
        for tc in pending
    ]
    logger.info("工具预算耗尽，强制收敛: 未执行调用=%s", [tc.get("name") for tc in pending])

    prompt = (state.get("system_prompt") or "") + _CONCLUDE_HINT
    history = trim_history(list(state.get("messages") or []) + patches,
                           settings.HISTORY_MAX_MESSAGES)
    history = repair_dangling_tool_calls(history)
    messages: List[AnyMessage] = [SystemMessage(content=prompt)]
    messages.extend(history)

    resp = await (await get_client()).ainvoke(messages)
    return {"messages": patches + [resp]}


async def finalize(state: AgentState, config: RunnableConfig) -> Dict[str, Any]:
    """收口节点：把最终答复提取到 `reply` 供路由层落库，空回复保持空串。"""
    last = _last_ai_message(state.get("messages") or [])
    reply = (last.text or "").strip() if last else ""
    if not reply:
        logger.warning("Agent 未产出有效答复: user_id=%s", state.get("user_id", 0))
    return {"reply": reply}


def should_act(state: AgentState) -> str:
    """条件边：决定继续循环、收敛还是结束，返回 `"act"` / `"conclude"` / `"finalize"`。"""
    pending = _pending_tool_calls(state)
    if not pending:
        # 模型没有请求工具，说明它认为信息够了——这条 AI 消息就是答案。
        return NODE_FINALIZE
    if int(state.get("step") or 0) >= max(1, int(settings.AGENT_MAX_STEPS)):
        return NODE_CONCLUDE
    return NODE_ACT


_graph = None
# 当前编译出的图是否带 checkpointer。人工审批靠它保存中断现场，无 saver 时必须失败关闭。
_graph_has_saver = False


def approval_available() -> bool:
    """人工审批通道是否可用：图编译时注入了 checkpointer 才为 True，否则敏感工具应直接拒绝执行。"""
    return _graph_has_saver


def get_chat_agent():
    """取得（首次调用时编译）对话 Agent 图，按进程缓存一份。

    图本身无状态（状态在 checkpoint 里），编译成本不低；编译时注入 checkpointer 与长期记忆 store。
    """
    global _graph, _graph_has_saver
    if _graph is not None:
        return _graph

    builder = StateGraph(AgentState)
    builder.add_node(NODE_PREPARE, prepare)
    builder.add_node(NODE_AGENT, call_model)
    builder.add_node(NODE_ACT, run_tools)
    builder.add_node(NODE_CONCLUDE, conclude)
    builder.add_node(NODE_FINALIZE, finalize)

    builder.add_edge(START, NODE_PREPARE)
    builder.add_edge(NODE_PREPARE, NODE_AGENT)
    # 唯一的条件边：循环与否由模型产出的 tool_calls 决定。
    builder.add_conditional_edges(
        NODE_AGENT,
        should_act,
        {NODE_ACT: NODE_ACT, NODE_CONCLUDE: NODE_CONCLUDE, NODE_FINALIZE: NODE_FINALIZE},
    )
    builder.add_edge(NODE_ACT, NODE_AGENT)
    builder.add_edge(NODE_CONCLUDE, NODE_FINALIZE)
    builder.add_edge(NODE_FINALIZE, END)

    saver = checkpoint.get_saver()
    _graph_has_saver = saver is not None
    _graph = builder.compile(checkpointer=saver, store=memstore.get_store())
    logger.info("AgentLoop 图已编译: max_steps=%s groups=%s approval_available=%s",
                settings.AGENT_MAX_STEPS, settings.AGENT_TOOL_GROUPS, _graph_has_saver)
    return _graph


async def preview_knowledge(state: AgentState) -> List[dict]:
    """mock 模式下的引用预览：按与正式链路一致的关键词判定做一次直达检索。

    mock 不调用模型也就没有工具决策，但前端仍应看到能命中哪些资料；检索失败只记日志、返回空列表。
    """
    query = (state.get("query") or "").strip()
    if not settings.RAG_ENABLED or not query:
        return []
    _, needs_evidence = classify_hints(query)
    if not needs_evidence:
        return []
    try:
        pet = _pet_info(state)
        return await kb_search.retrieve(query, pet_species=pet.species or []) or []
    except Exception:
        logger.warning("mock 模式预检索失败（忽略）", exc_info=True)
        return []
