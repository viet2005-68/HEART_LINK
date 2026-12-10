package com.example.heartlink.chat;

/** Identifiers captured while the message and its match are still in the write transaction. */
record MessageCreated(long matchId, long messageId, long userAId, long userBId) {}
