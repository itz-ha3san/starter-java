package edu.softwarelab.starter.service;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.softwarelab.starter.domain.S5InquiryRepository;
import edu.softwarelab.starter.domain.S5InquiryRepository.DueInquiry;
import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferEvent;
import edu.softwarelab.starter.domain.TransferEventType;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class S5InquiryScheduler {
    private static final Logger log = LoggerFactory.getLogger(S5InquiryScheduler.class);

    private static final int BATCH_SIZE = 50;
    private static final int MAX_ATTEMPTS = 20;
    private static final long INITIAL_DELAY_SECONDS = 30;
    private static final long MAX_DELAY_SECONDS = 300;

    private final S5InquiryRepository inquiries;
    private final TransferRepository transfers;
    private final S5InquiryCommandService commands;
    private final ObjectMapper objectMapper;

    public S5InquiryScheduler(S5InquiryRepository inquiries, TransferRepository transfers,
                              S5InquiryCommandService commands, ObjectMapper objectMapper) {
        this.inquiries = inquiries;
        this.transfers = transfers;
        this.commands = commands;
        this.objectMapper = objectMapper;
    }

    @Scheduled(fixedDelayString = "${s3.s5.inquiry.poll-interval-ms:1000}")
    @Transactional
    public void dispatchDueInquiries() {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);

        inquiries.discoverEligibleTransfers(now);
        inquiries.completeResolvedTracking();

        List<DueInquiry> due = inquiries.lockDueBatch(now, BATCH_SIZE);

        for (DueInquiry item : due) {
            Transfer transfer = transfers.findById(item.transferId()).orElse(null);

            if (transfer == null || !isAwaitingExternalDecision(transfer.status())) {
                inquiries.complete(item.transferId());
                continue;
            }

            if (item.attempts() >= MAX_ATTEMPTS || !now.isBefore(item.deadlineAt())) {
                escalate(item, now);
                continue;
            }

            int attemptNo = item.attempts() + 1;
            OffsetDateTime nextAttemptAt = now.plusSeconds(nextDelaySeconds(attemptNo));

            if (nextAttemptAt.isAfter(item.deadlineAt()))
                nextAttemptAt = item.deadlineAt();
            UUID messageId = commands.enqueue(transfer, attemptNo, nextAttemptAt);

            log.info("S5 inquiry queued transfer={} attempt={} message_id={} next_attempt_at={}",
                    transfer.id(), attemptNo, messageId, nextAttemptAt);
        }
    }

    private void escalate(DueInquiry item, OffsetDateTime now) {
        String reason = item.attempts() >= MAX_ATTEMPTS ? "MAX_ATTEMPTS_EXCEEDED" : "INQUIRY_DEADLINE_EXCEEDED";
        if (!inquiries.escalate(item.transferId(), reason))
            return;

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("reason", reason);
        details.put("attempts", item.attempts());
        details.put("started_at", item.startedAt());
        details.put("deadline_at", item.deadlineAt());
        details.put("action", "OPERATOR_REVIEW_REQUIRED");
        details.put("financial_action", "NONE");
        details.put("transfer_status", "UNCHANGED");

        try {
            String payload = objectMapper.writeValueAsString(details);

            transfers.saveEvent(new TransferEvent(UUID.randomUUID(), item.transferId(),
                    TransferEventType.S5_INQUIRY_ESCALATED, payload, now));

            log.warn("S5 inquiry escalated for operator review transfer={} attempts={} reason={}",
                    item.transferId(), item.attempts(), reason);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize S5 inquiry escalation for " + item.transferId(), ex);
        }
    }

    private static boolean isAwaitingExternalDecision(TransferStatus status) {
        return status == TransferStatus.FUNDS_RESERVED || status == TransferStatus.CLEARING
                || status == TransferStatus.EXECUTING;
    }

    private static long nextDelaySeconds(int completedAttempts) {
        long delay = INITIAL_DELAY_SECONDS;

        for (int i = 0; i < completedAttempts; i++) {
            delay = Math.min(MAX_DELAY_SECONDS, delay * 2);
            if (delay == MAX_DELAY_SECONDS)
                break;
        }

        return delay;
    }
}
