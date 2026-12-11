import importlib.util
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent.parent / "scripts" / "setup_instagram_session.py"
spec = importlib.util.spec_from_file_location("setup_instagram_session", SCRIPT)
setup = importlib.util.module_from_spec(spec)
spec.loader.exec_module(setup)


class TwoFactorRequired(Exception):
    pass


class ChallengeRequired(Exception):
    pass


class FakeClient:
    def __init__(self, outcomes):
        self.outcomes = list(outcomes)
        self.calls = []
        self.sessionid_calls = []

    def login_by_sessionid(self, sessionid):
        self.sessionid_calls.append(sessionid)
        outcome = self.outcomes.pop(0)
        if isinstance(outcome, Exception):
            raise outcome
        return outcome

    def login(self, username, password, verification_code=None):
        self.calls.append((username, password, verification_code))
        outcome = self.outcomes.pop(0)
        if outcome is not None:
            raise outcome


class LoginWith2faTests(unittest.TestCase):
    def test_plain_login_no_prompt(self):
        client = FakeClient([None])
        result = setup.login_with_2fa(
            client, "user", "secret", prompt=lambda _: self.fail("prompted"))
        self.assertIsNone(result)
        self.assertEqual(client.calls, [("user", "secret", None)])

    def test_two_factor_prompts_and_retries_with_code(self):
        client = FakeClient([TwoFactorRequired(), None])
        prompts = []
        result = setup.login_with_2fa(
            client, "user", "secret",
            prompt=lambda text: prompts.append(text) or " 123456 ")
        self.assertIsNone(result)
        self.assertEqual(
            prompts, ["Two-factor code from your authenticator app or SMS: "])
        self.assertEqual(
            client.calls,
            [("user", "secret", None), ("user", "secret", "123456")])

    def test_two_factor_empty_code(self):
        client = FakeClient([TwoFactorRequired()])
        result = setup.login_with_2fa(client, "user", "secret", prompt=lambda _: " ")
        self.assertEqual(result, "no-code")
        self.assertEqual(len(client.calls), 1)

    def test_challenge_reported_not_raised(self):
        client = FakeClient([ChallengeRequired()])
        result = setup.login_with_2fa(
            client, "user", "secret", prompt=lambda _: self.fail("prompted"))
        self.assertEqual(result, "challenge")

    def test_challenge_after_code_reported(self):
        client = FakeClient([TwoFactorRequired(), ChallengeRequired()])
        result = setup.login_with_2fa(client, "user", "secret", prompt=lambda _: "123456")
        self.assertEqual(result, "challenge")

    def test_other_errors_raise(self):
        client = FakeClient([ValueError("bad password")])
        with self.assertRaises(ValueError):
            setup.login_with_2fa(client, "user", "secret", prompt=lambda _: "123456")


class LoginBySessionidTests(unittest.TestCase):
    def test_sessionid_login_ok(self):
        client = FakeClient([True])
        self.assertIsNone(setup.login_by_sessionid(client, "abc123"))
        self.assertEqual(client.sessionid_calls, ["abc123"])

    def test_sessionid_rejected_false(self):
        client = FakeClient([False])
        with self.assertRaises(ValueError):
            setup.login_by_sessionid(client, "stale")

    def test_sessionid_error_raises(self):
        client = FakeClient([ChallengeRequired()])
        with self.assertRaises(ChallengeRequired):
            setup.login_by_sessionid(client, "abc123")


if __name__ == "__main__":
    unittest.main()
