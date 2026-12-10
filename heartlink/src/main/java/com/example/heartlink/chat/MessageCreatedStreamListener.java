package com.example.heartlink.chat;

import com.example.heartlink.notification.UserEventStream;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
class MessageCreatedStreamListener {
    private final UserEventStream stream;

    MessageCreatedStreamListener(UserEventStream stream) {
        this.stream = stream;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onMessageCreated(MessageCreated event) {
        var hint = new Hint(event.matchId(), event.messageId());
        stream.publish(event.userAId(), "message.created", null, hint);
        stream.publish(event.userBId(), "message.created", null, hint);
    }

    private record Hint(@JsonProperty("match_id") long matchId, @JsonProperty("message_id") long messageId) {}
}
