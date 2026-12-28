package com.bulkmate.common.mail;

import java.time.Instant;

public record EmailMessage(String to, String subject, String body, Instant sentAt) {}
