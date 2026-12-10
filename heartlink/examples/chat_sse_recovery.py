"""Read one Heartlink chat through REST, using SSE only as a prompt to catch up."""

import argparse
from http.client import HTTPException
import json
import os
import time
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import Request, urlopen


def message_hints(lines):
    event = ""
    data = []
    for raw in lines:
        line = raw.decode("utf-8").rstrip("\r\n")
        if not line:
            if event == "message.created" and data:
                yield json.loads("\n".join(data))
            event, data = "", []
        else:
            field, _, value = line.partition(":")
            value = value.removeprefix(" ")
            if field == "event":
                event = value
            elif field == "data":
                data.append(value)


class ChatRecovery:
    def __init__(self, base_url, token, match_id, after, display):
        self.base_url = base_url.rstrip("/")
        self.token = token
        self.match_id = match_id
        self.after = after
        self.display = display

    def open(self, path, accept):
        request = Request(self.base_url + path, headers={"Accept": accept})
        request.add_unredirected_header("Authorization", "Bearer " + self.token)
        return urlopen(request, timeout=25)

    def catch_up(self):
        while True:
            previous = self.after
            query = urlencode({"after": self.after, "limit": 20})
            path = f"/api/v1/matches/{self.match_id}/messages?{query}"
            with self.open(path, "application/json") as response:
                page = json.load(response)
            for message in page["items"]:
                if message["id"] > self.after:
                    self.display(message)
                    self.after = message["id"]
            self.after = max(self.after, page["next_after"])
            if not page["has_more"]:
                return
            if self.after <= previous:
                raise ValueError("Chat cursor did not advance")

    def run_session(self):
        with self.open("/api/v1/notifications/stream", "text/event-stream") as stream:
            # Connect first so new hints can arrive while REST catches up on offline messages.
            self.catch_up()
            for hint in message_hints(stream):
                if hint["match_id"] == self.match_id and hint["message_id"] > self.after:
                    self.catch_up()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", default="http://127.0.0.1:8080")
    parser.add_argument("--match-id", required=True, type=int)
    parser.add_argument("--after", default=0, type=int, help="Last message ID already shown")
    args = parser.parse_args()
    token = os.environ.get("HEARTLINK_ACCESS_TOKEN")
    if not token or args.match_id < 1 or args.after < 0:
        parser.error("Set HEARTLINK_ACCESS_TOKEN and pass a positive match ID and a non-negative cursor")

    chat = ChatRecovery(args.base_url, token, args.match_id, args.after,
                        lambda message: print(json.dumps(message, ensure_ascii=False), flush=True))
    try:
        while True:
            delay = 3
            try:
                chat.run_session()
            except HTTPError as error:
                with error:
                    if error.code != 429 and not 500 <= error.code < 600:
                        parser.exit(1, f"Chat recovery stopped on HTTP {error.code}, after={chat.after}\n")
                    retry_after = error.headers.get("Retry-After", "")
                    if retry_after.isdecimal():
                        delay = max(delay, int(retry_after))
            except (URLError, TimeoutError, ConnectionError, HTTPException):
                pass
            time.sleep(delay)
    except KeyboardInterrupt:
        print(f"Last processed message ID: {chat.after}")


if __name__ == "__main__":
    main()
