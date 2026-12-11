package com.clinic.opendental.service.Impl;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** What the AI Assistant's own SQL may and may not do. */
class AssistantSqlTest {

    @Test
    void readQueriesOverTheViewsAreAllowed() {
        assertThat(AssistantSql.check("""
                SELECT count(DISTINCT pat_num) FROM od_records
                WHERE resource = 'allergies' AND data->>'StatusIsActive' = 'true'
                """)).isNull();
        assertThat(AssistantSql.check("""
                WITH done AS (SELECT prov_num, sum(proc_fee) AS production FROM procedure_logs
                              WHERE proc_status = 'C' AND proc_date >= date '2026-11-01' GROUP BY prov_num)
                SELECT p.abbrev, d.production FROM done d JOIN providers p ON p.prov_num = d.prov_num
                ORDER BY d.production DESC;
                """)).isNull();
        // words that only look like keywords
        assertThat(AssistantSql.check("SELECT updated_at, created_at FROM patients WHERE l_name = 'Consult Set'")).isNull();
    }

    @Test
    void writesAndMoreThanOneStatementAreRefused() {
        assertThat(AssistantSql.check("DELETE FROM patients")).contains("Only SELECT");
        assertThat(AssistantSql.check("SELECT 1; DROP TABLE patients")).contains("one statement");
        assertThat(AssistantSql.check("WITH x AS (DELETE FROM patients RETURNING *) SELECT * FROM x")).contains("only read");
        assertThat(AssistantSql.check("SELECT * FROM patients -- all")).contains("comments");
        assertThat(AssistantSql.check("")).isNotNull();
    }

    @Test
    void theRealTablesOtherSchemasAndCatalogsCantBeReached() {
        assertThat(AssistantSql.check("SELECT api_key FROM public.clinics")).isNotNull();
        assertThat(AssistantSql.check("SELECT * FROM \"public\".\"patients\"")).contains("without a schema");
        assertThat(AssistantSql.check("SELECT * FROM auth.users")).contains("without a schema");
        assertThat(AssistantSql.check("SELECT * FROM information_schema.tables")).contains("without a schema");
        assertThat(AssistantSql.check("SELECT rolname FROM pg_roles")).isNotNull();
        assertThat(AssistantSql.check("SELECT pg_sleep(60)")).isNotNull();
    }

    @Test
    void functionsThatRunSqlTextOrChangeSettingsAreRefused() {
        assertThat(AssistantSql.check("SELECT query_to_xml('select * from clinics', true, true, '')")).isNotNull();
        assertThat(AssistantSql.check("SELECT set_config('role', 'postgres', false)")).isNotNull();
        assertThat(AssistantSql.check("SELECT current_setting('search_path')")).isNotNull();
        assertThat(AssistantSql.check("SELECT * FROM ts_stat('select 1')")).isNotNull();
    }

    @Test
    void identifiersAndSecretsCantBeAskedFor() {
        assertThat(AssistantSql.check("SELECT ssn FROM patients")).contains("Social security");
        assertThat(AssistantSql.check("SELECT data->>'SSN' FROM od_records")).contains("Social security");
        assertThat(AssistantSql.check("SELECT data->>'Password' FROM od_records WHERE resource = 'userods'")).isNotNull();
    }

    @Test
    void viewsShowOnlyTheClinicsRowsAndTheChosenColumns() {
        UUID clinic = UUID.fromString("11111111-2222-3333-4444-555555555555");

        assertThat(AssistantSql.createView("patients", "patients", List.of("pat_num", "l_name"), clinic))
                .isEqualTo("CREATE TEMP VIEW patients AS SELECT \"pat_num\", \"l_name\" FROM public.patients "
                        + "WHERE clinic_id = '11111111-2222-3333-4444-555555555555'");
        assertThat(AssistantSql.createRecordsView(clinic, List.of("allergies", "payments")))
                .contains("clinic_id = '11111111-2222-3333-4444-555555555555'", "deleted_at IS NULL",
                        "resource IN ('allergies', 'payments')");
        assertThat(AssistantSql.createRecordsView(clinic, List.of())).contains("resource IN (NULL)");
    }
}
