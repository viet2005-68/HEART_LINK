import io
import json
import unittest
from unittest.mock import patch

from chat_sse_recovery import ChatRecovery


def page(ids, next_after, has_more=False):
    return io.BytesIO(json.dumps({"items": [{"id": value} for value in ids],
                                  "next_after": next_after, "has_more": has_more}).encode())


def hints(*match_and_message_ids):
    frames = [":connected\n\n"]
    for match_id, message_id in match_and_message_ids:
        frames.append(f'event:message.created\ndata:{{"match_id":{match_id},"message_id":{message_id}}}\n\n')
    return io.BytesIO("".join(frames).encode())


class ChatRecoveryTests(unittest.TestCase):
    def test_reconnect_drains_backlog_and_ignores_duplicate_or_other_match_hints(self):
        displayed = []
        client = ChatRecovery("http://localhost:8080", "test-token", 7, 10, displayed.append)
        with patch.object(client, "open", side_effect=[
            hints((7, 12)), page([11], 11), page([12], 12),
            hints((7, 18), (9, 20), (7, 17), (7, 19)),
            page([14, 15], 15, True), page([17, 18], 18), page([19], 19),
        ]) as opened:
            client.run_session()
            client.run_session()

        self.assertEqual([row["id"] for row in displayed], [11, 12, 14, 15, 17, 18, 19])
        self.assertEqual(client.after, 19)
        history_path = "/api/v1/matches/7/messages?after="
        self.assertEqual([call.args[0] for call in opened.call_args_list], [
            "/api/v1/notifications/stream", history_path + "10&limit=20", history_path + "11&limit=20",
            "/api/v1/notifications/stream", history_path + "12&limit=20", history_path + "15&limit=20",
            history_path + "18&limit=20",
        ])

    def test_failed_display_keeps_checkpoint_before_unprocessed_message(self):
        displayed = []

        def display(message):
            if message["id"] == 12:
                raise RuntimeError("display failed")
            displayed.append(message["id"])

        client = ChatRecovery("http://localhost:8080", "test-token", 7, 10, display)
        with patch.object(client, "open", return_value=page([11, 12], 12)):
            with self.assertRaises(RuntimeError):
                client.catch_up()

        self.assertEqual(displayed, [11])
        self.assertEqual(client.after, 11)


if __name__ == "__main__":
    unittest.main()
