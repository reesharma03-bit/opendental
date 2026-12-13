package com.clinic.opendental.service.Impl;

import com.clinic.opendental.client.OpenDentalClient;
import com.clinic.opendental.model.Clinic;
import com.clinic.opendental.service.Impl.OdResourceCatalog.Resource;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import java.util.Locale;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Copies Open Dental resources that have no dedicated table into
 * {@code od_resource_records}, one JSON row per Open Dental record.
 *
 * <p>Built for millions of rows: each page lands in the unlogged {@code od_sync_staging}
 * table and is merged with one statement that only writes rows whose content hash
 * changed, so re-syncing unchanged data writes nothing. The keys seen during the run
 * stay in staging (without their JSON) and decide which rows Open Dental no longer has.</p>
 */
@Service
@Slf4j
public class ResourceMirrorService {

    /** Stop calling a resource's parents after this many failures in a row (Open Dental is likely down). */
    private static final int MAX_CONSECUTIVE_FAILURES = 20;

    /** Changes made in the dashboard that have not reached Open Dental yet; the sync leaves those records alone. */
    private static final String QUEUED = """
            SELECT 1 FROM od_sync_queue q
            WHERE q.clinic_id = %1$s.clinic_id
              AND q.entity_type = 'resource:' || %1$s.resource
              AND q.local_id::text = %1$s.record_key
              AND q.status IN ('PENDING', 'IN_PROGRESS', 'FAILED')
            """;

    /** One fetched page into staging; the hash is taken over the normalised JSON. */
    private static final String STAGE = """
            INSERT INTO od_sync_staging (batch_id, clinic_id, resource, record_key, pat_num, od_tstamp, data, data_hash)
            VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, md5(?::jsonb::text))
            ON CONFLICT DO NOTHING
            """;

    /**
     * Inserts new records and updates only those whose hash changed (or that had been
     * removed). Returns one row per record written: true when it was inserted.
     */
    private static final String MERGE = """
            INSERT INTO od_resource_records AS t
                (clinic_id, resource, record_key, pat_num, data, data_hash, od_tstamp, synced_at, seen_at)
            SELECT s.clinic_id, s.resource, s.record_key, s.pat_num, s.data, s.data_hash, s.od_tstamp, now(), now()
            FROM od_sync_staging s
            WHERE s.batch_id = ? AND NOT EXISTS (%s)
            ON CONFLICT (clinic_id, resource, record_key) DO UPDATE
            SET pat_num = EXCLUDED.pat_num, data = EXCLUDED.data, data_hash = EXCLUDED.data_hash,
                od_tstamp = EXCLUDED.od_tstamp, synced_at = now(), seen_at = now(), deleted_at = NULL
            WHERE t.data_hash IS DISTINCT FROM EXCLUDED.data_hash OR t.deleted_at IS NOT NULL
            RETURNING (xmax = 0)
            """.formatted(QUEUED.formatted("s"));

    /** After merging a page, keep only its keys under the run's batch (for pruning), without the JSON. */
    private static final String KEEP_KEYS = """
            INSERT INTO od_sync_staging (batch_id, clinic_id, resource, record_key, data, data_hash)
            SELECT ?, clinic_id, resource, record_key, '{}'::jsonb, '' FROM od_sync_staging WHERE batch_id = ?
            ON CONFLICT DO NOTHING
            """;

    private static final String DROP_BATCH = "DELETE FROM od_sync_staging WHERE batch_id = ?";

    /**
     * Removes records this run did not see, after a clean fetch. Spared: dashboard changes
     * still on their way to Open Dental, temporary keys, and rows saved after the run began.
     */
    private static final String PRUNE = """
            DELETE FROM od_resource_records r
            WHERE r.clinic_id = ? AND r.resource = ? AND r.synced_at < ? AND r.record_key NOT LIKE '-%%'
              AND NOT EXISTS (SELECT 1 FROM od_sync_staging k
                              WHERE k.batch_id = ? AND k.resource = r.resource AND k.record_key = r.record_key)
              AND NOT EXISTS (%s)
            """.formatted(QUEUED.formatted("r"));

    /** A run that only visited some patients / appointments may only remove what belongs to them. */
    private static final String PRUNE_FOR_PATIENTS = PRUNE + " AND r.pat_num = ANY(?::bigint[])";
    private static final String PRUNE_FOR_APPOINTMENTS = PRUNE + " AND (r.data ->> 'AptNum') = ANY(?::text[])";

    /**
     * Patients worth a per-patient call tonight: changed or added in the last week, seen or
     * booked within 30 days, plus a seventh of everyone else (by PatNum), so the whole
     * practice is still covered once a week.
     */
    private static final String RECENT_PATIENTS = """
            SELECT p.pat_num FROM patients p
            WHERE p.clinic_id = ? AND p.pat_num > 0
              AND (p.updated_at >= now() - interval '7 days'
                   OR p.created_at >= now() - interval '7 days'
                   OR p.pat_num % 7 = extract(dow FROM now())::int
                   OR EXISTS (SELECT 1 FROM appointments a
                              WHERE a.clinic_id = p.clinic_id AND a.pat_num = p.pat_num
                                AND a.apt_date_time BETWEEN now() - interval '30 days' AND now() + interval '30 days'))
            ORDER BY p.pat_num
            """;

    /** Appointments within 30 days of today, plus a seventh of the rest. */
    private static final String RECENT_APPOINTMENTS = """
            SELECT apt_num FROM appointments
            WHERE clinic_id = ? AND apt_num > 0
              AND (apt_date_time BETWEEN now() - interval '30 days' AND now() + interval '30 days'
                   OR apt_num % 7 = extract(dow FROM now())::int)
            ORDER BY apt_num
            """;

    /** Patients added or changed in the last week only: for a per-patient resource that has had nothing. */
    private static final String CHANGED_PATIENTS = """
            SELECT pat_num FROM patients
            WHERE clinic_id = ? AND pat_num > 0
              AND (updated_at >= now() - interval '7 days' OR created_at >= now() - interval '7 days')
            ORDER BY pat_num
            """;

    /**
     * Per-patient resources that can only exist when the clinic has set something up first:
     * a patient can't be on a discount plan the clinic doesn't have. One call to the list
     * decides whether calling Open Dental for every patient is worth it.
     */
    static final Map<String, String> NEEDS_ANY = Map.of("discountplansubs", "/discountplans");

    /**
     * Per-patient resources that newer Open Dental versions also list in one call (PatNum
     * optional: allergies from 26.1.15, medicationpats from 25.4.14). The one call is tried
     * first; an older version answers 400 "PatNum is required" and the patients are asked.
     */
    static final java.util.Set<String> LIST_WHEN_ALLOWED = java.util.Set.of("allergies", "medicationpats");

    /**
     * Which parents a per-patient / per-appointment resource is fetched for. Open Dental
     * allows about one call per second, so calling it for every patient every night does
     * not fit in a night for a large practice.
     */
    public enum Scope {
        /** Every patient / appointment (Force Sync). */
        ALL,
        /** Recently active ones plus a rolling seventh of the rest (nightly). */
        RECENT,
        /** Only patients added or changed in the last week (a resource that had nothing last time). */
        CHANGED
    }

    private static final DateTimeFormatter OD_TIMESTAMP =DateTimeFormatter.ofPattern("yyyy-MM-dd[ ]['T']HH:mm:ss");
    private static final DateTimeFormatter OD_TIMESTAMP_OUT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int MAX_PAGES = 10_000;

    private final OpenDentalClient client;
    private final JdbcTemplate jdbc;
    /**
     * The pool runs with auto-commit off, so every write needs a transaction. Each page is
     * its own short one: no connection is held while waiting on Open Dental.
     */
    private final TransactionTemplate tx;

    /** Calls are paced to Open Dental's rate limit by the client (see OpenDentalRateLimiter). */
    public ResourceMirrorService(OpenDentalClient client, JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.client = client;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactionManager);
    }

    /**
     * Outcome of syncing one resource for one clinic. {@code records} is what Open Dental
     * returned; {@code inserted}/{@code updated} what was actually written; {@code removed}
     * what Open Dental no longer has.
     */
    public record Result(String resource, int records, int failedCalls, String error,
                         int inserted, int updated, int removed, Timestamp latestChange) {
        public Result(String resource, int records, int failedCalls, String error) {
            this(resource, records, failedCalls, error, 0, 0, 0, null);
        }

        public boolean ok() {
            return error == null && failedCalls == 0;
        }

        public int unchanged() {
            return Math.max(0, records - inserted - updated);
        }
    }

    /**
     * Live progress of one resource during a full sync (shown on the Sync activity view), and how
     * it is stopped part-way (pause, disconnect) and continued later after the last parent done.
     */
    public static final class Progress {
        final BooleanSupplier stop;
        /** Continue a per-patient / per-parent resource after this parent id; null = from the start. */
        final Long startAfterParent;
        public volatile int parentsDone;
        public volatile int parentsTotal;
        public volatile int records;
        /** The last parent finished: where a stopped run continues. */
        public volatile Long lastParent;
        /** Stopped part-way: nothing was removed, the rest is done on the next run. */
        public volatile boolean stopped;

        public Progress(BooleanSupplier stop, Long startAfterParent) {
            this.stop = stop == null ? () -> false : stop;
            this.startAfterParent = startAfterParent;
            this.lastParent = startAfterParent;
        }

        public static Progress none() {
            return new Progress(null, null);
        }
    }

    /** Thrown inside a page loop when the sync is stopped part-way. */
    private static final class Stopped extends RuntimeException {
        Stopped() {
            super("stopped", null, false, false);
        }
    }

    /**
     * Copies every row of one resource. Rows Open Dental no longer returns are removed,
     * but only when every call for the resource succeeded.
     */
    public Result sync(Clinic clinic, Resource resource, Timestamp runStart) {
        return sync(clinic, resource, runStart, Scope.ALL);
    }

    /** As {@link #sync(Clinic, Resource, Timestamp)}, fetching per-parent resources for {@code scope}'s parents. */
    public Result sync(Clinic clinic, Resource resource, Timestamp runStart, Scope scope) {
        return sync(clinic, resource, runStart, scope, Progress.none());
    }

    /**
     * As {@link #sync(Clinic, Resource, Timestamp, Scope)}, reporting {@code progress} as it goes and
     * stopping between pages / parents when it says so. Continuing a per-parent resource part-way
     * removes only what belongs to the parents visited (or nothing, for other parents).
     */
    public Result sync(Clinic clinic, Resource resource, Timestamp runStart, Scope scope, Progress progress) {
        Counter counter = new Counter(UUID.randomUUID());
        boolean partial = progress.startAfterParent != null && !resource.isList();
        try {
            List<Long> parents = null;
            if (resource.isList()) {
                for (Map<String, String> pass : resource.passes()) {
                    forEachPage(clinic, resource.path(), pass, rows -> {
                        if (progress.stop.getAsBoolean()) throw new Stopped();
                        save(clinic, resource, rows, null, counter);
                        progress.records = counter.records;
                    });
                }
            } else if (!partial && LIST_WHEN_ALLOWED.contains(resource.resource()) && listedInOneCall(clinic, resource, counter, progress)) {
                // read whole, like a list: nothing narrows what is removed below
            } else {
                List<Long> all = clinicHasAny(clinic, resource) ? parentIds(clinic, resource, scope) : List.of();
                parents = partial ? all.stream().filter(id -> id > progress.startAfterParent).toList() : all;
                progress.parentsTotal = all.size();
                progress.parentsDone = all.size() - parents.size();
                syncPerParent(clinic, resource, parents, counter, progress);
            }
            if (progress.stopped) {
                return new Result(resource.resource(), counter.records, counter.failedCalls, "stopped",
                        counter.inserted, counter.updated, 0, counter.latestChange);
            }
            if (counter.failedCalls == 0 && !(partial && !scoped(resource))) {
                String prune = PRUNE;
                List<Object> args = new ArrayList<>(List.of(clinic.getId(), resource.resource(), runStart, counter.runBatch));
                if ((scope != Scope.ALL || partial) && parents != null && scoped(resource)) {
                    prune = OdResourceCatalog.PATIENTS.equals(resource.parent()) ? PRUNE_FOR_PATIENTS : PRUNE_FOR_APPOINTMENTS;
                    args.add(parents.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(",", "{", "}")));
                }
                String sql = prune;
                Integer removed = tx.execute(status -> jdbc.update(sql, args.toArray()));
                counter.removed = removed == null ? 0 : removed;
                if (counter.removed > 0) {
                    log.info("Removed {} {} row(s) no longer in Open Dental (clinic {})",
                            counter.removed, resource.resource(), clinic.getClinicCode());
                }
            }
            refreshTyped(clinic, resource.resource());
            return counter.result(resource.resource());
        } catch (Stopped e) {
            progress.stopped = true;
            return new Result(resource.resource(), counter.records, counter.failedCalls, "stopped",
                    counter.inserted, counter.updated, 0, counter.latestChange);
        } catch (HttpClientErrorException.NotFound e) {
            if (!notInThisVersion(e)) {
                log.warn("Syncing {} for clinic {} failed: {}", resource.resource(), clinic.getClinicCode(), e.getMessage());
                return new Result(resource.resource(), counter.records, counter.failedCalls + 1, e.getMessage(),
                        counter.inserted, counter.updated, 0, counter.latestChange);
            }
            // Not a failure: there is nothing to read until the practice updates Open Dental. Nothing is removed.
            log.info("{} is not offered by clinic {}'s Open Dental version yet; skipped", resource.resource(), clinic.getClinicCode());
            return new Result(resource.resource(), 0, 0, null);
        } catch (Exception e) {
            log.warn("Syncing {} for clinic {} failed: {}", resource.resource(), clinic.getClinicCode(), e.getMessage());
            return new Result(resource.resource(), counter.records, counter.failedCalls + 1, e.getMessage(),
                    counter.inserted, counter.updated, 0, counter.latestChange);
        } finally {
            dropBatch(counter, resource);
        }
    }

    /**
     * Copies only the records Open Dental changed since {@code since}, using the resource's
     * documented change filter ({@link OdChangeFilters}; DateTStamp for the others). Nothing
     * is removed: deletes are only detected by a full {@link #sync}. Throws when Open Dental
     * refuses a call or a page can't be saved, so the caller keeps its checkpoint and backs off.
     */
    public Result syncChanged(Clinic clinic, Resource resource, LocalDateTime since) {
        if (!resource.isList()) {
            throw new IllegalArgumentException(resource.resource() + " is fetched per parent and has no change filter");
        }
        String param = OdChangeFilters.param(resource.resource());
        if (param == null) {
            throw new IllegalArgumentException(resource.resource() + ": " + OdChangeFilters.UNFILTERED.get(resource.resource()));
        }
        Counter counter = new Counter(UUID.randomUUID());
        try {
            for (Map<String, String> pass : resource.passes()) {
                forEachPage(clinic, resource.path(), with(pass, param, since.format(OD_TIMESTAMP_OUT)),
                        rows -> save(clinic, resource, rows, null, counter));
            }
            refreshTyped(clinic, resource.resource());
            return counter.result(resource.resource());
        } finally {
            dropBatch(counter, resource);
        }
    }

    /**
     * Records Open Dental pushed by webhook (full rows): merged like a sync page, so only
     * real changes are written and a change still waiting to go to Open Dental is kept.
     *
     * @return records written
     */
    public int applyWebhookRows(Clinic clinic, String resourceName, List<JsonNode> rows) {
        Resource resource = OdResourceCatalog.find(resourceName);
        if (resource == null || rows.isEmpty()) {
            return 0;
        }
        Counter counter = new Counter(UUID.randomUUID());
        try {
            save(clinic, resource, rows, null, counter);
            refreshTyped(clinic, resource.resource());
            return counter.inserted + counter.updated;
        } finally {
            dropBatch(counter, resource);
        }
    }

    /**
     * Records Open Dental reported deleted by webhook. A deletion is skipped for a record with
     * a dashboard change still waiting to go to Open Dental.
     *
     * @return records removed
     */
    public int removeWebhookRows(Clinic clinic, String resourceName, List<JsonNode> rows) {
        Resource resource = OdResourceCatalog.find(resourceName);
        if (resource == null || rows.isEmpty()) {
            return 0;
        }
        List<String> keys = new ArrayList<>();
        for (JsonNode row : rows) {
            JsonNode key = row.get(resource.keyField());
            if (key != null && !key.isNull() && !key.asText().isBlank()) keys.add(key.asText());
        }
        if (keys.isEmpty()) {
            log.warn("{} deletion webhook without {}: nothing removed", resourceName, resource.keyField());
            return 0;
        }
        String array = keys.stream().map(k -> "\"" + k.replace("\"", "") + "\"").collect(java.util.stream.Collectors.joining(",", "{", "}"));
        Integer removed = tx.execute(status -> jdbc.update("""
                        DELETE FROM od_resource_records r
                        WHERE r.clinic_id = ? AND r.resource = ? AND r.record_key = ANY(?::text[])
                          AND NOT EXISTS (%s)
                        """.formatted(QUEUED.formatted("r")), clinic.getId(), resource.resource(), array));
        refreshTyped(clinic, resource.resource());
        return removed == null ? 0 : removed;
    }

    /** Resources that also have an own table (lab_cases, medication_pats): bring it in step. */
    private void refreshTyped(Clinic clinic, String resource) {
        if (TypedTableRefresh.covers(resource)) {
            TypedTableRefresh.refresh(jdbc, tx, clinic.getId(), resource);
        }
    }

    /**
     * Whether Open Dental filters this resource by its change filter: asked for changes after
     * a date far in the future it must answer with nothing, and the records we hold must carry
     * the timestamp. An endpoint that ignores the filter returns everything. For the APIs in
     * {@link OdChangeFilters} only the documented parameter is tried (the call confirms this
     * clinic's Open Dental is recent enough for it). An undocumented one must also be shown to
     * really filter ({@link #verifiedFilter}) before it is relied on.
     */
    public boolean acceptsChangedSince(Clinic clinic, Resource resource) {
        if (!resource.isList()) {
            return false;
        }
        String param = OdChangeFilters.param(resource.resource());
        if (param == null) {
            return false;
        }
        if (OdChangeFilters.needsVerifying(resource.resource())) {
            boolean verified = verifiedFilter(clinic, resource, param);
            log.info("{} (clinic {}): undocumented {} filter {}", resource.resource(), clinic.getClinicCode(), param,
                    verified ? "verified, pulling changes only" : "not honoured, reading in full");
            return verified;
        }
        Boolean stamped = jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM od_resource_records WHERE clinic_id = ? AND resource = ? AND od_tstamp IS NOT NULL)",
                Boolean.class, clinic.getId(), resource.resource());
        if (!Boolean.TRUE.equals(stamped)) {
            return false;
        }
        for (Map<String, String> pass : resource.passes()) {
            try {
                if (!rows(get(clinic, resource.path(), with(pass, param, "2099-01-01 00:00:00"))).isEmpty()) {
                    return false; // the filter is ignored
                }
            } catch (HttpClientErrorException.NotFound e) {
                // some endpoints answer "nothing found" with 404
            } catch (HttpClientErrorException e) {
                return false; // the filter is not accepted
            }
        }
        return true;
    }

    /**
     * Shows that Open Dental really filters an undocumented parameter: asked for changes after
     * a far-future time it returns nothing, and asked for changes since just before the newest
     * stamp we hold it returns that record and only records stamped after that time. An endpoint
     * that ignores the parameter fails the second check (it returns older records too), one that
     * refuses it fails either.
     */
    private boolean verifiedFilter(Clinic clinic, Resource resource, String param) {
        Timestamp newest = jdbc.queryForObject(
                "SELECT max(od_tstamp) FROM od_resource_records WHERE clinic_id = ? AND resource = ? AND deleted_at IS NULL",
                Timestamp.class, clinic.getId(), resource.resource());
        if (newest == null) {
            return false;
        }
        String field = OdChangeFilters.stampField(resource.resource());
        Timestamp since = Timestamp.valueOf(newest.toLocalDateTime().minusSeconds(1));
        int recent = 0;
        try {
            for (Map<String, String> pass : resource.passes()) {
                List<JsonNode> future;
                try {
                    future = rows(get(clinic, resource.path(), with(pass, param, "2099-01-01 00:00:00")));
                } catch (HttpClientErrorException.NotFound e) {
                    future = List.of();
                }
                if (!future.isEmpty()) {
                    return false; // the parameter is ignored
                }
                List<JsonNode> rows;
                try {
                    rows = rows(get(clinic, resource.path(),
                            with(pass, param, since.toLocalDateTime().format(OD_TIMESTAMP_OUT))));
                } catch (HttpClientErrorException.NotFound e) {
                    rows = List.of();
                }
                for (JsonNode row : rows) {
                    Timestamp stamp = odTimestamp(row, field);
                    if (stamp == null || !stamp.after(since)) {
                        return false; // returned something older: not filtered by this field
                    }
                }
                recent += rows.size();
            }
        } catch (HttpClientErrorException e) {
            return false; // the parameter is refused
        }
        return recent > 0;
    }

    private static Map<String, String> with(Map<String, String> params, String name, String value) {
        Map<String, String> all = new HashMap<>(params);
        all.put(name, value);
        return all;
    }

    private void dropBatch(Counter counter, Resource resource) {
        try {
            tx.executeWithoutResult(status -> jdbc.update(DROP_BATCH, counter.runBatch));
        } catch (Exception e) {
            log.warn("Could not clear sync staging for {}: {}", resource.resource(), e.getMessage());
        }
    }

    private void syncPerParent(Clinic clinic, Resource resource, List<Long> parents, Counter counter, Progress progress) {
        int consecutiveFailures = 0;
        for (Long parentId : parents) {
            if (progress.stop.getAsBoolean()) {
                progress.stopped = true;
                return;
            }
            try {
                if (resource.parentInPath()) {
                    save(clinic, resource, rows(get(clinic, resource.path().replace("{id}", String.valueOf(parentId)), Map.of())),
                            parentId, counter);
                } else {
                    forEachPage(clinic, resource.path(), Map.of(resource.parentField(), String.valueOf(parentId)),
                            rows -> save(clinic, resource, rows, parentId, counter));
                }
                consecutiveFailures = 0;
            } catch (HttpClientErrorException.NotFound e) {
                consecutiveFailures = 0; // nothing for this parent
            } catch (Exception e) {
                counter.failedCalls++;
                counter.lastError = resource.parentField() + " " + parentId + ": " + e.getMessage();
                if (++consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                    counter.lastError = "stopped after " + MAX_CONSECUTIVE_FAILURES
                            + " failed calls in a row; last: " + counter.lastError;
                    return;
                }
            }
            progress.lastParent = parentId;
            progress.parentsDone++;
            progress.records = counter.records;
        }
    }

    /**
     * Reads a {@link #LIST_WHEN_ALLOWED} resource in one paged call. False, with nothing read,
     * when this Open Dental version still requires a PatNum: it is then asked per patient.
     */
    private boolean listedInOneCall(Clinic clinic, Resource resource, Counter counter, Progress progress) {
        try {
            forEachPage(clinic, resource.path(), Map.of(), rows -> {
                if (progress.stop.getAsBoolean()) throw new Stopped();
                save(clinic, resource, rows, null, counter);
                progress.records = counter.records;
            });
            return true;
        } catch (HttpClientErrorException.BadRequest e) {
            if (!patientRequired(e)) throw e;
            log.info("{} (clinic {}): this Open Dental version needs a PatNum; reading per patient",
                    resource.resource(), clinic.getClinicCode());
            return false;
        }
    }

    /** Open Dental's answer to a list call without PatNum on versions where it is still required. */
    static boolean patientRequired(org.springframework.web.client.HttpStatusCodeException e) {
        String body = e.getResponseBodyAsString();
        return e.getStatusCode().value() == 400 && body != null && body.toLowerCase(Locale.ROOT).contains("patnum is required");
    }

    /**
     * Open Dental's answer for a resource its version doesn't have yet (404 "guardians is not a
     * valid resource."; guardians, patrestrictions and deposits arrived in 25.4). Retrying
     * won't help until the practice updates Open Dental.
     */
    static boolean notInThisVersion(org.springframework.web.client.HttpStatusCodeException e) {
        String body = e.getResponseBodyAsString();
        return e.getStatusCode().value() == 404 && body != null
                && body.toLowerCase(Locale.ROOT).contains("is not a valid resource");
    }

    /** Fetched per patient or per appointment: the resources a RECENT run narrows down. */
    private static boolean scoped(Resource resource) {
        return OdResourceCatalog.PATIENTS.equals(resource.parent()) || OdResourceCatalog.APPOINTMENTS.equals(resource.parent());
    }

    /**
     * False when the resource needs something the clinic has none of ({@link #NEEDS_ANY}), so
     * no patient can have it: one call instead of one per patient. When that call fails, the
     * patients are asked as usual.
     */
    boolean clinicHasAny(Clinic clinic, Resource resource) {
        String list = NEEDS_ANY.get(resource.resource());
        if (list == null) {
            return true;
        }
        try {
            if (!rows(get(clinic, list, Map.of())).isEmpty()) {
                return true;
            }
        } catch (HttpClientErrorException.NotFound e) {
            // "nothing found"
        } catch (Exception e) {
            log.warn("Could not check {} before {} (clinic {}): {}", list, resource.resource(), clinic.getClinicCode(), e.getMessage());
            return true;
        }
        log.info("Skipping {} for clinic {}: Open Dental has no {}", resource.resource(), clinic.getClinicCode(), list.substring(1));
        return false;
    }

    /**
     * True when a per-patient resource has nothing for this clinic although it has run before
     * (a run with a few failed calls counts): Open Dental had nothing for anyone asked, so
     * asking everyone every night is wasted calls. Sunday's full pass corrects a wrong guess.
     */
    public boolean nothingFound(Clinic clinic, Resource resource) {
        if (!OdResourceCatalog.PATIENTS.equals(resource.parent())) {
            return false;
        }
        Boolean empty = jdbc.queryForObject("""
                SELECT NOT EXISTS (SELECT 1 FROM od_resource_records WHERE clinic_id = ? AND resource = ?)
                   AND EXISTS (SELECT 1 FROM sync_runs WHERE clinic_id = ? AND resource = ? AND sync_type = 'resource')
                """, Boolean.class, clinic.getId(), resource.resource(), clinic.getId(), resource.resource());
        return Boolean.TRUE.equals(empty);
    }

    /** Ids to query a per-parent resource by, taken from what is already in our database. */
    List<Long> parentIds(Clinic clinic, Resource resource, Scope scope) {
        if (scope == Scope.CHANGED && OdResourceCatalog.PATIENTS.equals(resource.parent())) {
            return jdbc.queryForList(CHANGED_PATIENTS, Long.class, clinic.getId());
        }
        if (scope != Scope.ALL && OdResourceCatalog.PATIENTS.equals(resource.parent())) {
            return jdbc.queryForList(RECENT_PATIENTS, Long.class, clinic.getId());
        }
        if (scope != Scope.ALL && OdResourceCatalog.APPOINTMENTS.equals(resource.parent())) {
            return jdbc.queryForList(RECENT_APPOINTMENTS, Long.class, clinic.getId());
        }
        return switch (resource.parent()) {
            case OdResourceCatalog.PATIENTS -> jdbc.queryForList(
                    "SELECT pat_num FROM patients WHERE clinic_id = ? AND pat_num > 0 ORDER BY pat_num",
                    Long.class, clinic.getId());
            case OdResourceCatalog.APPOINTMENTS -> jdbc.queryForList(
                    "SELECT apt_num FROM appointments WHERE clinic_id = ? AND apt_num > 0 ORDER BY apt_num",
                    Long.class, clinic.getId());
            default -> jdbc.queryForList(
                    "SELECT DISTINCT (data ->> ?)::bigint FROM od_resource_records "
                            + "WHERE clinic_id = ? AND resource = ? AND (data ->> ?) ~ '^[0-9]+$' ORDER BY 1",
                    Long.class, resource.parentField(), clinic.getId(), resource.parent(), resource.parentField());
        };
    }

    /**
     * Reads a list page by page (Open Dental's Offset paging) and hands each page over as
     * it arrives, so a resource with millions of rows is never held in memory at once.
     * Stops on an empty or short page, or when an endpoint ignores Offset and repeats itself.
     */
    private void forEachPage(Clinic clinic, String path, Map<String, String> params, Consumer<List<JsonNode>> page) {
        List<JsonNode> previous = null;
        int offset = 0;
        for (int i = 0; i < MAX_PAGES; i++) {
            Map<String, String> pageParams = new HashMap<>(params);
            if (offset > 0) {
                pageParams.put("Offset", String.valueOf(offset));
            }
            List<JsonNode> rows = rows(get(clinic, path, pageParams));
            if (rows.isEmpty() || rows.equals(previous)) {
                return;
            }
            page.accept(rows);
            if (rows.size() < ReconciliationSyncService.OD_PAGE_SIZE) {
                return;
            }
            offset += rows.size();
            previous = rows;
        }
    }

    private JsonNode get(Clinic clinic, String path, Map<String, String> params) {
        return client.getRaw(path, params, clinic.getBaseUrl(), clinic.getApiKey());
    }

    /** Open Dental answers a list with an array and a single record with an object. */
    static List<JsonNode> rows(JsonNode body) {
        List<JsonNode> rows = new ArrayList<>();
        if (body == null || body.isNull() || body.isMissingNode()) {
            return rows;
        }
        if (body.isArray()) {
            body.forEach(rows::add);
        } else if (body.isObject()) {
            rows.add(body);
        }
        return rows;
    }

    /** Stages one page, merges what changed and keeps the page's keys for pruning, in one short transaction. */
    private void save(Clinic clinic, Resource resource, List<JsonNode> rows, Long parentId, Counter counter) {
        if (rows.isEmpty()) {
            return;
        }
        UUID page = UUID.randomUUID();
        List<Object[]> batch = new ArrayList<>(rows.size());
        for (JsonNode row : rows) {
            String json = row.toString();
            batch.add(new Object[]{
                    page,
                    clinic.getId(),
                    resource.resource(),
                    recordKey(resource, row, parentId),
                    patNum(resource, row, parentId),
                    odTimestamp(row, OdChangeFilters.stampField(resource.resource())),
                    json,
                    json});
        }
        tx.executeWithoutResult(status -> {
            jdbc.batchUpdate(STAGE, batch);
            List<Boolean> written = jdbc.queryForList(MERGE, Boolean.class, page);
            jdbc.update(KEEP_KEYS, counter.runBatch, page);
            jdbc.update(DROP_BATCH, page);
            for (Boolean inserted : written) {
                if (Boolean.TRUE.equals(inserted)) counter.inserted++;
                else counter.updated++;
            }
        });
        counter.records += rows.size();
        for (Object[] row : batch) {
            Timestamp stamp = (Timestamp) row[5];
            if (stamp != null && (counter.latestChange == null || stamp.after(counter.latestChange))) {
                counter.latestChange = stamp;
            }
        }
    }

    /** Open Dental's last-change time (DateTStamp), when the record carries one. */
    static Timestamp odTimestamp(JsonNode row) {
        return odTimestamp(row, "DateTStamp");
    }

    /** Open Dental's last-change time from {@code field} (see {@link OdChangeFilters#stampField}). */
    static Timestamp odTimestamp(JsonNode row, String field) {
        JsonNode stamp = row.get(field);
        if (stamp == null || !stamp.isTextual() || stamp.asText().isBlank() || stamp.asText().startsWith("0001")) {
            return null;
        }
        try {
            return Timestamp.valueOf(LocalDateTime.parse(stamp.asText().trim(), OD_TIMESTAMP));
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    static String recordKey(Resource resource, JsonNode row, Long parentId) {
        JsonNode key = row.get(resource.keyField());
        String value = key == null || key.isNull() || key.asText().isEmpty() ? sha256(row.toString()) : key.asText();
        return resource.parentInPath() ? parentId + ":" + value : value;
    }

    private static Long patNum(Resource resource, JsonNode row, Long parentId) {
        JsonNode patNum = row.get("PatNum");
        if (patNum != null && patNum.canConvertToLong() && patNum.asLong() > 0) {
            return patNum.asLong();
        }
        if (patNum != null && patNum.isTextual() && patNum.asText().matches("[0-9]+")) {
            return Long.parseLong(patNum.asText());
        }
        return OdResourceCatalog.PATIENTS.equals(resource.parent()) ? parentId : null;
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final class Counter {
        /** Staging batch holding the keys seen during this run. */
        final UUID runBatch;
        int records;
        int failedCalls;
        String lastError;
        int inserted;
        int updated;
        int removed;
        /** Newest DateTStamp among the records read: where the next change pull resumes. */
        Timestamp latestChange;

        Counter(UUID runBatch) {
            this.runBatch = runBatch;
        }

        Result result(String resource) {
            return new Result(resource, records, failedCalls, lastError, inserted, updated, removed, latestChange);
        }
    }
}
