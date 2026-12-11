package com.clinic.opendental.service.Impl;

import com.clinic.opendental.security.Permission;
import com.clinic.opendental.security.PermissionResolver;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.sql.ResultSetMetaData;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Lets the AI Assistant answer open questions ("how many patients have a latex allergy?",
 * "production by provider last month") with its own read-only SQL, safely:
 *
 * <ul>
 *   <li>The query runs in a transaction that is rolled back. Inside it, temporary views named
 *       after our tables ({@code patients}, {@code appointments}, {@code od_records}, ...) show only
 *       the signed-in clinic's rows, only what the user's role may read, and never SSNs or keys.</li>
 *   <li>The search path holds only those views, and the query may not name a schema, so the
 *       real tables (and other clinics, users, API keys) can't be reached.</li>
 *   <li>The query must be one SELECT (or WITH ... SELECT), runs read-only, with a time limit,
 *       and returns at most {@value #MAX_ROWS} rows. Functions that run SQL text, change
 *       settings or touch the server are refused.</li>
 * </ul>
 */
@Component
public class AssistantSql {

    static final int MAX_ROWS = 100;
    private static final String TIMEOUT = "15s";

    /** A table the assistant can query, under its own name, and the permission it needs. */
    record View(String name, Permission required, String description) {
    }

    /** Tables with their own schema that hold this practice's data (the empty ones are left out). */
    static final List<View> VIEWS = List.of(
            new View("patients", Permission.PATIENTS_READ, "One row per patient: names, birthdate, gender, pat_status "
                    + "(Patient, NonPatient, Inactive, Archived, Deceased, Prospective), contact details, address, "
                    + "date_first_visit, pri_prov, balances (bal_total, est_balance, ins_est), clinic_abbr."),
            new View("appointments", Permission.APPOINTMENTS_READ, "Appointments: apt_date_time, apt_status "
                    + "(Scheduled, Complete, Broken, UnschedList, Planned), pat_num, prov_num, op (operatory), "
                    + "proc_descript, note, is_new_patient, is_hygiene, date_time_arrived/seated/dismissed, is_deleted."),
            new View("procedure_logs", Permission.CLINICAL_READ, "Procedures: pat_num, proc_code, descript, proc_fee, "
                    + "proc_date, proc_status (C complete, TP treatment planned, EC/EO existing, R referred out, D deleted), "
                    + "tooth_num, surf, prov_num, apt_num (the appointment it is booked on), date_tp."),
            new View("providers", null, "Dentists and hygienists: prov_num, abbrev, f_name, l_name, specialty, prov_status."),
            new View("operatories", Permission.APPOINTMENTS_READ, "Chairs/rooms: operatory_num, abbrev, description, is_hygiene."),
            new View("schedules", Permission.APPOINTMENTS_READ, "Provider schedules: sched_date, prov_num, start_time, stop_time."),
            new View("documents", Permission.CLINICAL_READ, "Images and files in the chart: pat_num, description, "
                    + "date_created, doc_category, file_name, img_type."),
            new View("lab_cases", Permission.CLINICAL_READ, "Lab cases: pat_num, laboratory_num, date_time_sent/recd/due, lab_fee."),
            new View("pat_fields", Permission.PATIENTS_READ, "Custom patient fields: pat_num, field_name, field_value."));

    /** Never shown, at any depth: identifiers and secrets. */
    private static final Pattern HIDDEN_COLUMN = Pattern.compile("(?i)(ssn|password.*|.*secret.*|.*api_?key.*|raw|data_hash|seen_at)");

    private static final Pattern STARTS_AS_READ = Pattern.compile("(?is)^\\s*(select|with)\\b.*");
    /** A schema-qualified name, quoted or not: only our views (unqualified) may be used. */
    private static final Pattern SCHEMA_NAME = Pattern.compile(
            "(?i)\"?\\b(public|auth|storage|extensions|realtime|vault|graphql|graphql_public|pgsodium\\w*|net|cron"
                    + "|supabase_\\w+|information_schema|pg_\\w*)\\b\"?\\s*\\.");
    /** System catalogs and functions, and functions that run SQL text or change settings. */
    private static final Pattern FORBIDDEN_FUNCTION = Pattern.compile(
            "(?i)\\b(pg_\\w+|set_config|current_setting|query_to_xml\\w*|table_to_xml\\w*|cursor_to_xml\\w*"
                    + "|schema_to_xml\\w*|database_to_xml\\w*|ts_stat|ts_rewrite|dblink\\w*|lo_\\w+|nextval|setval"
                    + "|currval|inet_\\w+|txid_\\w+|version)\\b");
    private static final Pattern WRITE_WORD = Pattern.compile(
            "(?i)\\b(insert|update|delete|merge|drop|alter|create|grant|revoke|truncate|copy|call|execute"
                    + "|prepare|listen|notify|vacuum|reset)\\b");

    private static final Pattern SENSITIVE_WORD = Pattern.compile("(?i)(ssn|password|secret|api_?key|customerkey)");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final PermissionResolver permissionResolver;

    public AssistantSql(JdbcTemplate jdbc, PlatformTransactionManager transactionManager,
                        PermissionResolver permissionResolver) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactionManager);
        this.permissionResolver = permissionResolver;
    }

    // ------------------------------------------------------------------ describe

    /** The views this user can query, with their columns, and the Open Dental record types in od_records. */
    Map<String, Object> describe(UUID clinicId, Set<Permission> permissions) {
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, List<String>> columns = columns();
        List<Map<String, Object>> views = new ArrayList<>();
        for (View view : allowedViews(permissions)) {
            views.add(Map.of("view", view.name(), "about", view.description(),
                    "columns", columns.getOrDefault(view.name(), List.of())));
        }
        views.add(Map.of("view", "od_records", "about", "Every other Open Dental record type, one row per record: "
                        + "resource (the type), record_key, pat_num, data (jsonb with Open Dental's own field names, "
                        + "read with data->>'Field'), od_tstamp (when Open Dental last changed it).",
                "columns", List.of("resource", "record_key", "pat_num", "data", "od_tstamp")));
        out.put("views", views);
        List<String> resources = allowedResources(permissions);
        // Compact ("allergies: 451 records"): this overview is re-sent on every later step of an answer.
        out.put("od_records_types", resources.isEmpty() ? List.of() : jdbc.query(
                "SELECT resource, count(*) AS records FROM od_resource_records "
                        + "WHERE clinic_id = ? AND deleted_at IS NULL AND resource = ANY(?) GROUP BY resource ORDER BY resource",
                (rs, i) -> rs.getString("resource") + ": " + rs.getLong("records") + " records",
                clinicId, resources.toArray(String[]::new)));
        return out;
    }

    /** The fields one od_records type has (from a sample of its records), with an example record. */
    Map<String, Object> describeRecords(UUID clinicId, Set<Permission> permissions, String resource) {
        if (!allowedResources(permissions).contains(resource)) {
            return Map.of("error", "No record type '" + resource + "' that your role can read. Call describe_data for the list.");
        }
        List<String> fields = jdbc.queryForList("""
                SELECT DISTINCT k FROM (
                    SELECT data FROM od_resource_records
                    WHERE clinic_id = ? AND resource = ? AND deleted_at IS NULL LIMIT 200) s,
                    jsonb_object_keys(s.data) AS k
                ORDER BY k
                """, String.class, clinicId, resource);
        List<String> example = jdbc.queryForList("SELECT data::text FROM od_resource_records WHERE clinic_id = ? "
                + "AND resource = ? AND deleted_at IS NULL ORDER BY od_tstamp DESC NULLS LAST LIMIT 1", String.class, clinicId, resource);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("resource", resource);
        out.put("fields", fields.stream().filter(f -> !HIDDEN_COLUMN.matcher(f).matches()).toList());
        out.put("example", example.isEmpty() ? null : parseJson(example.get(0)));
        out.put("how_to_read", "SELECT data->>'Field' FROM od_records WHERE resource = '" + resource + "'. Values are text: "
                + "cast numbers with ::numeric and dates with ::date; '0001-01-01' means no date; true/false are the strings "
                + "'true'/'false'.");
        return out;
    }

    // ------------------------------------------------------------------ query

    /** Runs the assistant's query against this clinic's views; problems come back as {"error": ...} for it to fix. */
    Map<String, Object> query(UUID clinicId, Set<Permission> permissions, String sql) {
        String problem = check(sql);
        if (problem != null) {
            return Map.of("error", problem);
        }
        String query = sql.trim().replaceAll(";\\s*$", "");
        Map<String, List<String>> columns = columns();
        try {
            return tx.execute(status -> {
                status.setRollbackOnly(); // the temporary views go with it
                for (View view : allowedViews(permissions)) {
                    jdbc.execute(createView(view.name(), view.name(), columns.getOrDefault(view.name(), List.of()), clinicId));
                }
                jdbc.execute(createRecordsView(clinicId, allowedResources(permissions)));
                jdbc.execute("SET LOCAL search_path = pg_temp");
                jdbc.execute("SET LOCAL statement_timeout = '" + TIMEOUT + "'");
                jdbc.execute("SET LOCAL transaction_read_only = on");
                return jdbc.query("SELECT * FROM (" + query + ") AS answer LIMIT " + (MAX_ROWS + 1), rs -> {
                    ResultSetMetaData meta = rs.getMetaData();
                    List<String> names = new ArrayList<>();
                    for (int c = 1; c <= meta.getColumnCount(); c++) names.add(meta.getColumnLabel(c));
                    List<Map<String, Object>> rows = new ArrayList<>();
                    boolean truncated = false;
                    while (rs.next()) {
                        if (rows.size() == MAX_ROWS) {
                            truncated = true;
                            break;
                        }
                        Map<String, Object> row = new LinkedHashMap<>();
                        for (int c = 1; c <= names.size(); c++) {
                            if (HIDDEN_COLUMN.matcher(names.get(c - 1)).matches()) continue;
                            // jsonb as JSON, so sensitive fields inside it are scrubbed like any other
                            boolean json = meta.getColumnTypeName(c).toLowerCase().startsWith("json");
                            row.put(names.get(c - 1), json ? parseJson(rs.getString(c)) : value(rs.getObject(c)));
                        }
                        rows.add(row);
                    }
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("row_count", rows.size());
                    out.put("truncated", truncated);
                    if (truncated) out.put("note", "Only the first " + MAX_ROWS + " rows. Aggregate (count, sum, group by) for totals.");
                    out.put("rows", rows);
                    return out;
                });
            });
        } catch (Exception e) {
            return Map.of("error", "The query failed: " + rootMessage(e));
        }
    }

    /** Why a query is refused, or null when it may run. */
    static String check(String sql) {
        if (sql == null || sql.isBlank()) return "Write a SELECT query.";
        String body = sql.trim().replaceAll(";\\s*$", "");
        if (body.contains(";")) return "Only one statement, without ';' inside it.";
        if (body.contains("--") || body.contains("/*")) return "Leave out SQL comments.";
        if (!STARTS_AS_READ.matcher(body).matches()) return "Only SELECT (or WITH ... SELECT) queries are allowed.";
        if (SCHEMA_NAME.matcher(body).find()) return "Use the view names on their own, without a schema (e.g. patients, not public.patients).";
        if (FORBIDDEN_FUNCTION.matcher(body).find()) return "System catalogs and functions like pg_*, set_config or *_to_xml are not allowed.";
        if (WRITE_WORD.matcher(body).find()) return "The query may only read data (no INSERT, UPDATE, DELETE, DDL or similar).";
        if (SENSITIVE_WORD.matcher(body).find()) return "Social security numbers, passwords and keys can't be read.";
        return null;
    }

    // ------------------------------------------------------------------ views

    private List<View> allowedViews(Set<Permission> permissions) {
        return VIEWS.stream().filter(v -> v.required() == null || permissions.contains(v.required())).toList();
    }

    /** Open Dental record types in od_resource_records that this role may read. */
    private List<String> allowedResources(Set<Permission> permissions) {
        return Stream.concat(OdResourceCatalog.LISTS.stream(), OdResourceCatalog.PER_PARENT.stream())
                .map(OdResourceCatalog.Resource::resource)
                .distinct()
                .filter(r -> permissionResolver.allowed(permissions, r, false))
                .sorted()
                .toList();
    }

    /** Our tables' columns, minus the hidden ones. */
    private Map<String, List<String>> columns() {
        Map<String, List<String>> out = new LinkedHashMap<>();
        jdbc.query("SELECT table_name, column_name FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = ANY(?) ORDER BY table_name, ordinal_position",
                rs -> {
                    String column = rs.getString("column_name");
                    if (!HIDDEN_COLUMN.matcher(column).matches()) {
                        out.computeIfAbsent(rs.getString("table_name"), t -> new ArrayList<>()).add(column);
                    }
                },
                (Object) VIEWS.stream().map(View::name).toArray(String[]::new));
        return out;
    }

    static String createView(String view, String table, List<String> columns, UUID clinicId) {
        String select = columns.isEmpty() ? "*" : columns.stream().map(c -> "\"" + c + "\"").collect(Collectors.joining(", "));
        return "CREATE TEMP VIEW " + view + " AS SELECT " + select + " FROM public." + table
                + " WHERE clinic_id = '" + clinicId + "'";
    }

    static String createRecordsView(UUID clinicId, List<String> resources) {
        String allowed = resources.isEmpty() ? "NULL"
                : resources.stream().map(r -> "'" + r.replace("'", "''") + "'").collect(Collectors.joining(", "));
        return "CREATE TEMP VIEW od_records AS SELECT resource, record_key, pat_num, data, od_tstamp "
                + "FROM public.od_resource_records WHERE clinic_id = '" + clinicId + "' AND deleted_at IS NULL "
                + "AND resource IN (" + allowed + ")";
    }

    private static Object value(Object value) {
        if (value == null || value instanceof Number || value instanceof Boolean || value instanceof String) {
            return value instanceof BigDecimal d ? d.stripTrailingZeros().toPlainString() : value;
        }
        if (value instanceof Timestamp t) return t.toLocalDateTime().toString().replace('T', ' ');
        return value.toString();
    }

    private static Object parseJson(String text) {
        if (text == null) return null;
        try {
            return JSON.readTree(text);
        } catch (Exception e) {
            return text;
        }
    }

    private static String rootMessage(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        String message = root.getMessage() == null ? root.getClass().getSimpleName() : root.getMessage();
        return message.length() > 400 ? message.substring(0, 400) + "…" : message;
    }
}
