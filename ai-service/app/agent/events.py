"""AgentLoop 与 SSE 接入层之间的事件适配：挑出该下发的 token 与新增的引用来源。

判断收敛在此处，路由层无需知道图里有哪些节点。每次模型调用都会产 token（决策轮、改写轮、收口轮），
但只有 `agent` 的非工具调用轮与 `conclude` 的收口轮是答案，按节点名 + 是否带 `tool_call_chunks` 过滤。
"""

import logging
from typing import Any, Dict, List, Optional

from langchain_core.messages import AIMessageChunk

from app.agent.graph import NODE_ACT, NODE_AGENT, NODE_CONCLUDE, NODE_PREPARE

logger = logging.getLogger(__name__)

# 允许把 token 下发给用户的节点：agent 的答案轮 + 预算耗尽时的收口轮。
_ANSWER_NODES = frozenset({NODE_AGENT, NODE_CONCLUDE})
# 可能产出引用来源的节点：工具执行节点（正常检索）与准备节点（多模态预检索）。
_REF_NODES = (NODE_ACT, NODE_PREPARE)


def extract_refs(payload: Any) -> Optional[List[dict]]:
    """从一次 `updates` 事件里提取新增引用来源，本批没有引用时返回 None。"""
    if not isinstance(payload, dict):
        return None
    for node in _REF_NODES:
        update = payload.get(node)
        if not isinstance(update, dict):
            continue
        refs = update.get("knowledge")
        if refs:
            return list(refs)
    return None


def extract_interrupt(payload: Any) -> Optional[Dict[str, Any]]:
    """从一次 `updates` 事件里取出人工审批请求，不是审批中断时返回 None。"""
    if not isinstance(payload, dict):
        return None
    raw = payload.get("__interrupt__")
    if not raw:
        return None
    first = raw[0] if isinstance(raw, (list, tuple)) else raw
    value = getattr(first, "value", None)
    if not isinstance(value, dict) or value.get("type") != "approval":
        logger.warning("收到未知类型的中断，已忽略: %r", value)
        return None
    return {"approvalId": str(getattr(first, "id", "") or ""), **value}


def is_answer_chunk(chunk: Any, meta: Optional[Dict[str, Any]]) -> bool:
    """判断流式片段是否是应下发给用户的答案正文。

    按节点名过滤，并挡掉带 `tool_call_chunks` 的片段（模型先说一句「我查一下」再去调工具的那句）。
    """
    if not isinstance(chunk, AIMessageChunk):
        return False
    if (meta or {}).get("langgraph_node") not in _ANSWER_NODES:
        return False
    if getattr(chunk, "tool_call_chunks", None):
        return False
    return bool(chunk.text)
