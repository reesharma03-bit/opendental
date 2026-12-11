package com.clinic.opendental.service.Impl;

import com.clinic.opendental.repository.ClinicRepository;
import com.clinic.opendental.security.CurrentClinic;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Where each patient stands, from the Open Dental data already copied to the database:
 * how they found the practice, their treatment stage, the value of their case and what to do next.
 *
 * <ul>
 *   <li><b>Source:</b> the "Referred From" attached in Open Dental (refattaches).</li>
 *   <li><b>Stage:</b> from their procedures and appointments (see {@link #stage}).</li>
 *   <li><b>Case value:</b> fees of treatment-planned procedures; with none planned, of the
 *       procedures completed in the last 12 months.</li>
 *   <li><b>Next step:</b> the next appointment, else a broken or unscheduled appointment to
 *       rebook, else the treatment plan to follow up, else the recall (see {@link #nextStep}).</li>
 * </ul>
 */
@Service
public class PatientPipelineService {

    public static final String LEAD = "Lead";
    public static final String CONSULT_SET = "Consult Set";
    public static final String PRESENTED = "Presented";
    public static final String ACCEPTED = "Accepted";
    public static final String IN_TREATMENT = "In Treatment";
    public static final String COMPLETED = "Completed";

    /** One patient's pipeline values, as the Patients by procedure screen shows them. */
    public record PipelineRow(long patNum, String source, String stage, BigDecimal caseValue, String nextStep) {
    }

    /** What the database knows about one patient, before it is turned into a {@link PipelineRow}. */
    record Facts(long patNum, String source, int done, int doneRecent, int planned, int plannedBooked,
                 BigDecimal plannedValue, BigDecimal doneValue, LocalDate lastPlanned,
                 LocalDateTime nextAppointment, boolean brokenRecently, boolean unscheduled, LocalDate recallDue) {
    }

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH);

    /**
     * Per patient: procedure counts and fees (treatment-planned ones count as booked when on a
     * future scheduled appointment), appointments, the first "Referred From" and the earliest
     * active recall.
     */
    private static final String FACTS = """
            WITH pr AS (
                SELECT pl.pat_num,
                       count(*) FILTER (WHERE pl.proc_status = 'C') AS done,
                       count(*) FILTER (WHERE pl.proc_status = 'C' AND pl.proc_date >= current_date - 90) AS done_recent,
                       count(*) FILTER (WHERE pl.proc_status = 'TP') AS planned,
                       count(*) FILTER (WHERE pl.proc_status = 'TP' AND a.apt_num IS NOT NULL) AS planned_booked,
                       coalesce(sum(pl.proc_fee) FILTER (WHERE pl.proc_status = 'TP'), 0) AS planned_value,
                       coalesce(sum(pl.proc_fee) FILTER (WHERE pl.proc_status = 'C' AND pl.proc_date >= current_date - 365), 0) AS done_value,
                       max(pl.date_tp) FILTER (WHERE pl.proc_status = 'TP') AS last_tp
                FROM procedure_logs pl
                LEFT JOIN appointments a ON a.clinic_id = pl.clinic_id AND a.apt_num = pl.apt_num
                     AND a.apt_status = 'Scheduled' AND a.apt_date_time >= now() AND coalesce(a.is_deleted, false) = false
                WHERE pl.clinic_id = ? AND pl.pat_num IS NOT NULL
                GROUP BY pl.pat_num),
            ap AS (
                SELECT pat_num,
                       min(apt_date_time) FILTER (WHERE apt_status = 'Scheduled' AND apt_date_time >= now()) AS next_apt,
                       bool_or(apt_status = 'Broken' AND apt_date_time >= now() - interval '90 days') AS broken_recent,
                       bool_or(apt_status = 'UnschedList') AS unscheduled
                FROM appointments
                WHERE clinic_id = ? AND coalesce(is_deleted, false) = false
                GROUP BY pat_num),
            src AS (
                SELECT DISTINCT ON (pat_num) pat_num, nullif(trim(data ->> 'referralName'), '') AS source
                FROM od_resource_records
                WHERE clinic_id = ? AND resource = 'refattaches' AND deleted_at IS NULL AND data ->> 'ReferralType' = 'RefFrom'
                ORDER BY pat_num, data ->> 'RefDate'),
            rc AS (
                SELECT pat_num, min((data ->> 'DateDue')::date) AS recall_due
                FROM od_resource_records
                WHERE clinic_id = ? AND resource = 'recalls' AND deleted_at IS NULL
                  AND data ->> 'IsDisabled' = 'false' AND data ->> 'DateDue' > '0001-01-01'
                GROUP BY pat_num)
            SELECT p.pat_num, src.source,
                   coalesce(pr.done, 0) AS done, coalesce(pr.done_recent, 0) AS done_recent,
                   coalesce(pr.planned, 0) AS planned, coalesce(pr.planned_booked, 0) AS planned_booked,
                   coalesce(pr.planned_value, 0) AS planned_value, coalesce(pr.done_value, 0) AS done_value, pr.last_tp,
                   ap.next_apt, coalesce(ap.broken_recent, false) AS broken_recent,
                   coalesce(ap.unscheduled, false) AS unscheduled, rc.recall_due
            FROM patients p
            LEFT JOIN pr ON pr.pat_num = p.pat_num
            LEFT JOIN ap ON ap.pat_num = p.pat_num
            LEFT JOIN src ON src.pat_num = p.pat_num
            LEFT JOIN rc ON rc.pat_num = p.pat_num
            WHERE p.clinic_id = ? AND p.pat_num > 0
            """;

    private final JdbcTemplate jdbc;
    private final ClinicRepository clinicRepository;

    public PatientPipelineService(JdbcTemplate jdbc, ClinicRepository clinicRepository) {
        this.jdbc = jdbc;
        this.clinicRepository = clinicRepository;
    }

    /** Every patient of the signed-in user's clinic. */
    public List<PipelineRow> pipeline() {
        UUID clinicId = CurrentClinic.requireConnectedId(clinicRepository);
        LocalDate today = LocalDate.now();
        return jdbc.query(FACTS, (rs, i) -> row(facts(rs), today),
                clinicId, clinicId, clinicId, clinicId, clinicId);
    }

    static PipelineRow row(Facts f, LocalDate today) {
        String stage = stage(f);
        BigDecimal value = f.planned() > 0 ? f.plannedValue() : f.doneValue();
        return new PipelineRow(f.patNum(), f.source() == null ? "Not recorded" : f.source(), stage,
                value == null ? BigDecimal.ZERO : value, nextStep(f, stage, today));
    }

    /**
     * <ul>
     *   <li>In Treatment: work still planned and a procedure completed in the last 90 days.</li>
     *   <li>Accepted: planned work booked on a future appointment.</li>
     *   <li>Presented: planned work not booked yet.</li>
     *   <li>Consult Set: nothing planned, but a future appointment.</li>
     *   <li>Completed: nothing planned, procedures done before.</li>
     *   <li>Lead: nothing planned or done, no appointment.</li>
     * </ul>
     */
    static String stage(Facts f) {
        if (f.planned() > 0 && f.doneRecent() > 0) return IN_TREATMENT;
        if (f.planned() > 0 && f.plannedBooked() > 0) return ACCEPTED;
        if (f.planned() > 0) return PRESENTED;
        if (f.nextAppointment() != null) return CONSULT_SET;
        if (f.done() > 0) return COMPLETED;
        return LEAD;
    }

    static String nextStep(Facts f, String stage, LocalDate today) {
        if (f.nextAppointment() != null) return "Appointment on " + DAY.format(f.nextAppointment());
        if (f.brokenRecently()) return "Reschedule broken appointment";
        if (f.unscheduled()) return "On unscheduled list: call to book";
        if (f.planned() > 0) {
            return f.lastPlanned() == null ? "Follow up on treatment plan"
                    : "Follow up on treatment plan from " + DAY.format(f.lastPlanned());
        }
        if (f.recallDue() != null) {
            return (f.recallDue().isBefore(today) ? "Recall overdue since " : "Recall due ") + DAY.format(f.recallDue());
        }
        return LEAD.equals(stage) ? "Call to book first visit" : "No action needed";
    }

    private static Facts facts(ResultSet rs) throws SQLException {
        return new Facts(
                rs.getLong("pat_num"),
                rs.getString("source"),
                rs.getInt("done"),
                rs.getInt("done_recent"),
                rs.getInt("planned"),
                rs.getInt("planned_booked"),
                rs.getBigDecimal("planned_value"),
                rs.getBigDecimal("done_value"),
                date(rs.getDate("last_tp")),
                dateTime(rs.getTimestamp("next_apt")),
                rs.getBoolean("broken_recent"),
                rs.getBoolean("unscheduled"),
                date(rs.getDate("recall_due")));
    }

    private static LocalDate date(Date d) {
        return d == null ? null : d.toLocalDate();
    }

    private static LocalDateTime dateTime(Timestamp t) {
        return t == null ? null : t.toLocalDateTime();
    }
}
