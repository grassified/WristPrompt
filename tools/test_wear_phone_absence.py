"""Acceptance assertions fail closed; no ADB/network calls."""
import unittest
from wear_phone_absence import verify, verify_rendered


class PhoneAbsenceTest(unittest.TestCase):
    def report(self):
        return dict(bridgeLookups='0', bridgeRequests='0', busy='false', discoveries='1',
                    generations='2', completions='2', proof='READY', discoveryProblem='NONE',
                    model='debug-1', messages='4', billing='CHATGPT_PLAN', refreshes='0', lastInput='3')

    def test_multi_turn_valid(self):
        verify(self.report(), 'WATCH_ONLY_CHAT')

    def test_bridge_use_rejected(self):
        for key in ('bridgeLookups', 'bridgeRequests'):
            report = self.report(); report[key] = '1'
            with self.assertRaises(RuntimeError):
                verify(report, 'WATCH_ONLY_CHAT')

    def test_missing_context_or_billing_fallback_rejected(self):
        for key, value in [('lastInput', '1'), ('billing', 'OPENAI_API_KEY'), ('completions', '0')]:
            report = self.report(); report[key] = value
            with self.assertRaises(RuntimeError):
                verify(report, 'WATCH_ONLY_CHAT')

    def test_reauth_requires_blocked_state(self):
        report = self.report()
        with self.assertRaises(RuntimeError):
            verify(report, 'REAUTH_REQUIRED_PHONE_ABSENT')
        report.update(discoveries='0', generations='0', completions='0', proof='IDLE',
                      discoveryProblem='REAUTHORIZE', model='NONE', messages='0')
        verify(report, 'REAUTH_REQUIRED_PHONE_ABSENT')

    def test_reauth_scans_until_exact_label(self):
        from unittest.mock import Mock
        expected = 'Sign in again to continue'
        device = Mock(side_effect=[None, f'<node text="{expected} later"/>',
                                   None, None, f'<node text="{expected}"/>'])
        verify_rendered(device, 'REAUTH_REQUIRED_PHONE_ABSENT')
        self.assertEqual(device.call_args_list[2].args[1:3], ('input', 'swipe'))

    def test_reauth_stops_after_five_swipes(self):
        calls = []

        def device(*args):
            calls.append(args[1])
            return '<node text="Sign in again to continue later"/>'

        with self.assertRaisesRegex(RuntimeError, 'Expected rendered state missing'):
            verify_rendered(device, 'REAUTH_REQUIRED_PHONE_ABSENT')
        self.assertEqual(calls.count('input'), 5)
        self.assertEqual(calls.count('cat'), 6)

    def test_ordinary_chat_cannot_scroll_past_blocker(self):
        xml = '<root><node text="Using ChatGPT plan"/><node text="Phone unavailable"/></root>'
        with self.assertRaisesRegex(RuntimeError, 'Phone absence blocked'):
            verify_rendered(lambda *args: xml, 'WATCH_ONLY_CHAT')
