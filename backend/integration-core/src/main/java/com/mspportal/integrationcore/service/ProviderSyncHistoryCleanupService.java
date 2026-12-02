package com.mspportal.integrationcore.service;

import com.mspportal.integrationcore.cleanup.CleanupBatches;
import com.mspportal.integrationcore.cleanup.ProviderDataReferences;
import com.mspportal.integrationcore.repository.ProviderErrorRepository;
import com.mspportal.integrationcore.repository.ProviderSyncRunRepository;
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
public class ProviderSyncHistoryCleanupService {

    private static final Logger log = LoggerFactory.getLogger(ProviderSyncHistoryCleanupService.class);

    private final ProviderSyncRunRepository syncRunRepository;
    private final ProviderErrorRepository errorRepository;
    private final List<ProviderDataReferences> references;
    private final TransactionTemplate transactions;

    public ProviderSyncHistoryCleanupService(ProviderSyncRunRepository syncRunRepository, ProviderErrorRepository errorRepository,
                                             List<ProviderDataReferences> references, PlatformTransactionManager transactionManager) {
        this.syncRunRepository = syncRunRepository;
        this.errorRepository = errorRepository;
        this.references = references;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    /**
     * Keeps 30 days of sync history. Alerts and metrics of a deleted run keep their data, only sync_run_id becomes NULL:
     * the modules clear it first, device by device (§16), then errors and runs go in batches. No transaction spans it all.
     */
    @Scheduled(cron = "0 30 2 * * ?") // 2:30 AM, after the raw data cleanup
    public void cleanupOldRuns() {
        Instant cutoff = Instant.now().minus(30, ChronoUnit.DAYS); // once for the whole run
        boolean detached = references.stream().map(r -> r.detachSyncRunsStartedBefore(cutoff)).reduce(true, Boolean::logicalAnd);
        if (!detached) {
            log.warn("Sync history cleanup INCOMPLETE: some references to runs older than {} are left; nothing deleted, "
                    + "the next run tries again", cutoff);
            return;
        }
        if (CleanupBatches.run("Sync error cleanup", cutoff, transactions, () -> errorRepository.deleteOfRunsStartedBeforeNative(cutoff, CleanupBatches.SIZE))) {
            CleanupBatches.run("Sync run cleanup", cutoff, transactions, () -> syncRunRepository.deleteStartedBeforeNative(cutoff, CleanupBatches.SIZE));
        }
    }
}
