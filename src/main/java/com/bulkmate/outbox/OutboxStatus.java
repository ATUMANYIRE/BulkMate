package com.bulkmate.outbox;

public enum OutboxStatus { PENDING, PROCESSING, COMPLETED, RETRY, DEAD_LETTER }
