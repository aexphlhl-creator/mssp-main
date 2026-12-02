package com.mspportal.subscription.service;

import com.mspportal.common.tenant.TenantContext;
import com.mspportal.subscription.entity.Plan;
import com.mspportal.subscription.entity.TenantSubscription;
import com.mspportal.subscription.enums.SubscriptionStatus;
import com.mspportal.subscription.repository.TenantSubscriptionRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Plan limits are shown by the usage page in powers of 1024 (frontend formatBytes), so they are set in the same unit. */
class UsageServiceTest {

    private static final long GB = 1024L * 1024 * 1024;

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    @ParameterizedTest
    @CsvSource({"Bronze, 100", "Silver, 1024"}) // 100 GB and 1 TB, as the usage page shows them
    void theStorageLimitIsWhatThePlanSaysInTheUnitsThePageShows(String planName, long gigabytes) {
        Plan plan = new Plan();
        plan.setName(planName);
        TenantSubscription subscription = new TenantSubscription();
        subscription.setPlan(plan);
        TenantSubscriptionRepository subscriptions = mock(TenantSubscriptionRepository.class);
        when(subscriptions.findActiveSubscriptionByTenantId("T1", SubscriptionStatus.ACTIVE)).thenReturn(Optional.of(subscription));
        Query query = mock(Query.class);
        when(query.setParameter(anyString(), any())).thenReturn(query);
        when(query.getSingleResult()).thenReturn(0L);
        EntityManager entityManager = mock(EntityManager.class);
        when(entityManager.createNativeQuery(anyString())).thenReturn(query);
        TenantContext.setCurrentTenant("T1");

        long limit = new UsageService(subscriptions, entityManager).getUsage(null).getCategories().stream()
                .filter(c -> c.getName().equals("Backup Storage")).findFirst().orElseThrow().getLimit();

        assertEquals(gigabytes * GB, limit);
    }
}
