package com.ledger.ledgerservice.provider;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FailPointTest {

    private final List<Integer> halts = new ArrayList<>();

    @Test
    void haltsWithCode137OnlyAtTheArmedPoint() {
        FailPoint failPoint = new FailPoint(true, "after-capture", halts::add);

        failPoint.hit("after-card-refund");
        failPoint.at("after-void-call", UUID.randomUUID());
        assertThat(halts).isEmpty();

        failPoint.at("after-capture", UUID.randomUUID());
        assertThat(halts).containsExactly(137);
    }

    @Test
    void enabledWithoutAPointNeverHalts() {
        FailPoint failPoint = new FailPoint(true, "", halts::add);
        FailPoint.POINTS.forEach(failPoint::hit);
        assertThat(halts).isEmpty();
    }

    @Test
    void aPointWhileDisabledStopsTheStart() {
        assertThatThrownBy(() -> new FailPoint(false, "after-capture", halts::add))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ledger.failpoints.enabled");
    }

    @Test
    void anUnknownPointStopsTheStart() {
        assertThatThrownBy(() -> new FailPoint(true, "after-captrue", halts::add))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("known point");
    }

    @Test
    void everyPointTheDriversUseIsKnown() {
        assertThat(FailPoint.POINTS).containsExactlyInAnyOrder("after-capture", "after-card-refund",
                "after-void-call");
    }

    /** The real bean with real property resolution, as the container start sees it. */
    @Test
    void theBeanRefusesToStartWithAPointWhileDisabled() {
        new ApplicationContextRunner().withUserConfiguration(FailPoint.class)
                .withPropertyValues("ledger.failpoint=after-capture")
                .run(context -> assertThat(context).hasFailed());
        new ApplicationContextRunner().withUserConfiguration(FailPoint.class)
                .withPropertyValues("ledger.failpoint=after-capture", "ledger.failpoints.enabled=false")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void theBeanStartsWithNothingSetOrWithBothSet() {
        new ApplicationContextRunner().withUserConfiguration(FailPoint.class)
                .run(context -> assertThat(context).hasNotFailed().hasSingleBean(FailPoint.class));
        // An empty value is what Compose passes when the variable is unset.
        new ApplicationContextRunner().withUserConfiguration(FailPoint.class)
                .withPropertyValues("ledger.failpoint=", "ledger.failpoints.enabled=false")
                .run(context -> assertThat(context).hasNotFailed());
        new ApplicationContextRunner().withUserConfiguration(FailPoint.class)
                .withPropertyValues("ledger.failpoint=after-card-refund", "ledger.failpoints.enabled=true")
                .run(context -> assertThat(context).hasNotFailed());
    }
}
