package edu.softwarelab.starter.service;

import edu.softwarelab.starter.domain.Transfer;
import edu.softwarelab.starter.domain.TransferRepository;
import edu.softwarelab.starter.domain.TransferStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Scheduler adapter which advances S4-approved transfers to the S2 hold step.
 * Each item is delegated to a separate proxied service so the transfer change,
 * audit event and outbox insert commit or roll back as one transaction.
 */
@Service
public class TransferSagaService {
    private static final Logger log = LoggerFactory.getLogger(TransferSagaService.class);

    private final TransferRepository transferRepository;
    private final TransferSagaStepService sagaStepService;

    public TransferSagaService(TransferRepository transferRepository,
                               TransferSagaStepService sagaStepService) {
        this.transferRepository = transferRepository;
        this.sagaStepService = sagaStepService;
    }

    @Scheduled(fixedDelayString = "${s3.saga.poll-interval-ms:500}")
    public void advanceApprovedTransfers() {
        for (Transfer candidate : transferRepository.findByStatus(TransferStatus.RISK_APPROVED, 50)) {
            try {
                sagaStepService.startHold(candidate.id());
            } catch (RuntimeException ex) {
                log.error("Could not start S2 hold saga transfer={} correlation_id={}",
                        candidate.id(), candidate.correlationId(), ex);
            }
        }
    }
}
