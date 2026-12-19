package com.flightdelayinsurance.module.system;

import com.flightdelayinsurance.module.analytics.ReplicaReader;
import com.flightdelayinsurance.module.claim.ClaimDispatcher;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class BackgroundJobsTest {
    private static final String UPDATE="UPDATE analytics_watermark SET as_of=UTC_TIMESTAMP(3) WHERE id=1";
    private final JdbcTemplate db=mock(JdbcTemplate.class);
    private final ReplicaReader reader=mock(ReplicaReader.class);
    private final ClaimDispatcher dispatcher=mock(ClaimDispatcher.class);

    @Test void autoRefreshesWhenAnalyticsIsConfigured() {
        when(reader.configured()).thenReturn(true);
        when(db.update(UPDATE)).thenReturn(1);
        new BackgroundJobs(dispatcher,db,reader,false,"auto").refreshWatermark();
        verify(db).update(UPDATE);
    }

    @Test void autoWithoutAnalyticsAndExplicitDisableDoNotWrite() {
        new BackgroundJobs(dispatcher,db,reader,false,"auto").refreshWatermark();
        when(reader.configured()).thenReturn(true);
        new BackgroundJobs(dispatcher,db,reader,false,"false").refreshWatermark();
        verifyNoInteractions(db);
    }

    @Test void dedicatedWriterMayEnableHeartbeatWithoutAnalyticsPool() {
        when(db.update(UPDATE)).thenReturn(1);
        new BackgroundJobs(dispatcher,db,reader,false,"true").refreshWatermark();
        verify(db).update(UPDATE);
        assertThrows(IllegalArgumentException.class,()->new BackgroundJobs(dispatcher,db,reader,false,"unknown"));
    }
}
