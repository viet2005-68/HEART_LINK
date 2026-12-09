package com.example.heartlink.notification;

/** Best-effort live event delivery to all connected devices of one user on this instance. */
public interface UserEventStream {
    /** Enqueues an immutable payload. Callers publishing committed changes invoke this after commit. */
    void publish(long userId, String eventName, Long eventId, Object payload);
}
