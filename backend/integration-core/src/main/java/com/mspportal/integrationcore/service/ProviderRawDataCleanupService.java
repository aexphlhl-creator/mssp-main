package com.mspportal.integrationcore.service;

import com.mspportal.integrationcore.cleanup.CleanupBatches;
import com.mspportal.integrationcore.cleanup.ProviderDataReferences;
import com.mspportal.integrationcore.repository.ProviderRawDataRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

@Service
public class ProviderRawDataCleanupService {

    private static final Logger log = LoggerFactory.getLogger(ProviderRawDataCleanupService.class);

    private final ProviderRawDataRepository repository;
    private final List<ProviderDataReferences> references;
    private final TransactionTemplate transactions;

    public ProviderRawDataCleanupService(ProviderRawDataRepository repository, List<ProviderDataReferences> references,
                                         PlatformTransactionManager transactionManager) {
        this.repository = repository;
        this.references = references;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    /**
     * Keeps 30 days of raw data. The modules clear their references first, device by device (§16), then the rows go in
     * batches; a row a backup/security table still points at (no ON DELETE) stops the run as INCOMPLETE.
     */
    @Scheduled(cron = "0 0 2 * * ?") // Run at 2 AM every day
    public void cleanupOldData() {
        Instant cutoff = Instant.now().minus(30, ChronoUnit.DAYS); // once for the whole run
        boolean detached = references.stream().map(r -> r.detachRawDataCollectedBefore(cutoff)).reduce(true, Boolean::logicalAnd);
        if (!detached) {
            log.warn("Raw data cleanup INCOMPLETE: some references to raw data older than {} are left; nothing deleted, "
                    + "the next run tries again", cutoff);
            return;
        }
        CleanupBatches.run("Raw data cleanup", cutoff, transactions, () -> repository.deleteCollectedBeforeNative(cutoff, CleanupBatches.SIZE));
    }
}
