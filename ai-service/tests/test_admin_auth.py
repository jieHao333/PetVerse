"""管理端身份校验的多角色测试。

user.role 支持逗号分隔的多角色（如 "ADMIN,MERCHANT"），若按整串全等比对，
「管理员 + 商家」这类组合身份会被判定为无管理员权限，知识库与 AI 扩展管理页直接不可用。
"""

import json
import unittest

from app.admin_auth import ROLE_ADMIN, admin_denied, has_role


def _payload(resp) -> dict:
    """取出拒绝报文里的业务字段（JSONResponse 的内容在 body 字节串里）。"""
    return json.loads(resp.body)


class HasRoleTest(unittest.TestCase):
    """角色串解析：逐段比对，大小写与空格容错。"""

    def test_single_role(self):
        self.assertTrue(has_role("ADMIN", ROLE_ADMIN))
        self.assertFalse(has_role("MERCHANT", ROLE_ADMIN))

    def test_multi_role_contains_admin(self):
        self.assertTrue(has_role("ADMIN,MERCHANT", ROLE_ADMIN))
        self.assertTrue(has_role("MERCHANT,ADMIN", ROLE_ADMIN))
        self.assertTrue(has_role("USER,ADMIN,MERCHANT", ROLE_ADMIN))

    def test_whitespace_and_case(self):
        self.assertTrue(has_role("USER, ADMIN", ROLE_ADMIN))
        self.assertTrue(has_role("admin", ROLE_ADMIN))

    def test_multi_role_without_admin(self):
        self.assertFalse(has_role("USER,MERCHANT", ROLE_ADMIN))

    def test_empty(self):
        self.assertFalse(has_role(None, ROLE_ADMIN))
        self.assertFalse(has_role("", ROLE_ADMIN))
        self.assertFalse(has_role("  ", ROLE_ADMIN))


class AdminDeniedTest(unittest.TestCase):
    """放行与拒绝：组合身份放行，纯商家 403，未登录 401。"""

    def test_multi_role_admin_passes(self):
        self.assertIsNone(admin_denied("1", "ADMIN,MERCHANT", None, "知识库"))

    def test_single_admin_passes(self):
        self.assertIsNone(admin_denied("1", "ADMIN", None, "知识库"))

    def test_merchant_denied(self):
        resp = admin_denied("1", "MERCHANT", None, "知识库")
        self.assertIsNotNone(resp)
        self.assertEqual(_payload(resp)["code"], 403)

    def test_anonymous_denied(self):
        resp = admin_denied(None, "ADMIN,MERCHANT", None, "知识库")
        self.assertIsNotNone(resp)
        self.assertEqual(_payload(resp)["code"], 401)

    def test_direct_token_channel(self):
        """直连运维通道：令牌匹配即放行，与角色头无关。"""
        from app.config import settings

        original = settings.KB_ADMIN_TOKEN
        settings.KB_ADMIN_TOKEN = "ops-token"
        try:
            self.assertIsNone(admin_denied(None, None, "ops-token", "知识库"))
            self.assertIsNotNone(admin_denied(None, None, "wrong", "知识库"))
        finally:
            settings.KB_ADMIN_TOKEN = original


if __name__ == "__main__":
    unittest.main()
