package be.enrosed.inbox;

import io.quarkus.arc.profile.IfBuildProfile;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import org.jboss.logging.Logger;

/**
 * Round 9, legs (be-build.md 9.1 L1): the developer's H2 file keeps the unique constraint (mailbox_id, remote_id) that
 * Hibernate's schema update made for inbox_thread before round 9, and an update never drops a constraint. With filing
 * per correspondent a Gmail conversation can have several rows, so it goes here, once, in dev only. PostgreSQL gets
 * the same change through inbox-round9-legs-postgresql.sql (which also adds the unique index per leg; H2 has no
 * index on an expression, so a developer's H2 has no uniqueness per leg: the store's own look-up keeps one row).
 */
@ApplicationScoped
@IfBuildProfile("dev")
public class InboxLegsDevSchemaFix {
    private static final Logger LOG = Logger.getLogger(InboxLegsDevSchemaFix.class);

    @Inject
    EntityManager entities;

    void onStart(@Observes StartupEvent event) {
        try {
            /* Its own transaction: a refusal stays here and never stops the start. */
            QuarkusTransaction.requiringNew().run(() -> entities
                    .createNativeQuery("alter table inbox_thread drop constraint if exists uk_inbox_thread_remote").executeUpdate());
        } catch (RuntimeException failure) {
            LOG.debugf("inbox_thread unique constraint left as is: %s", failure.getClass().getSimpleName());
        }
    }
}
