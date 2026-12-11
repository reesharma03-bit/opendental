package com.clinic.opendental.service.Impl;

import com.clinic.opendental.service.Impl.PatientPipelineService.Facts;
import com.clinic.opendental.service.Impl.PatientPipelineService.PipelineRow;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/** A patient's stage, case value and next step, from their procedures, appointments and recalls. */
class PatientPipelineServiceTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 5);

    private static Facts facts(int done, int doneRecent, int planned, int booked, LocalDateTime nextApt,
                               boolean broken, boolean unscheduled, LocalDate recallDue) {
        return new Facts(7, null, done, doneRecent, planned, booked, new BigDecimal("2500.00"), new BigDecimal("300.00"),
                LocalDate.of(2026, 6, 15), nextApt, broken, unscheduled, recallDue);
    }

    @Test
    void plannedWorkWithRecentTreatmentIsInTreatment() {
        PipelineRow row = PatientPipelineService.row(facts(5, 1, 2, 0, null, false, false, null), TODAY);

        assertThat(row.stage()).isEqualTo("In Treatment");
        assertThat(row.caseValue()).isEqualByComparingTo("2500.00"); // the planned work
        assertThat(row.nextStep()).isEqualTo("Follow up on treatment plan from 15 Jun 2026");
    }

    @Test
    void plannedWorkOnAFutureAppointmentIsAccepted() {
        PipelineRow row = PatientPipelineService.row(
                facts(5, 0, 2, 1, LocalDateTime.of(2026, 12, 12, 9, 0), false, false, null), TODAY);

        assertThat(row.stage()).isEqualTo("Accepted");
        assertThat(row.nextStep()).isEqualTo("Appointment on 12 Dec 2026");
    }

    @Test
    void plannedWorkNotBookedIsPresented() {
        assertThat(PatientPipelineService.row(facts(5, 0, 2, 0, null, false, false, null), TODAY).stage())
                .isEqualTo("Presented");
    }

    @Test
    void aFutureAppointmentWithNothingPlannedIsConsultSet() {
        assertThat(PatientPipelineService.row(
                facts(0, 0, 0, 0, LocalDateTime.of(2026, 12, 20, 10, 0), false, false, null), TODAY).stage())
                .isEqualTo("Consult Set");
    }

    @Test
    void doneWithNothingPlannedIsCompletedValuedByTheLastYearAndShowsTheRecall() {
        PipelineRow overdue = PatientPipelineService.row(facts(5, 0, 0, 0, null, false, false, LocalDate.of(2026, 4, 26)), TODAY);
        PipelineRow due = PatientPipelineService.row(facts(5, 0, 0, 0, null, false, false, LocalDate.of(2027, 1, 10)), TODAY);

        assertThat(overdue.stage()).isEqualTo("Completed");
        assertThat(overdue.caseValue()).isEqualByComparingTo("300.00");
        assertThat(overdue.nextStep()).isEqualTo("Recall overdue since 26 Apr 2026");
        assertThat(due.nextStep()).isEqualTo("Recall due 10 Jan 2027");
    }

    @Test
    void nothingAtAllIsALeadWithNoSourceRecorded() {
        PipelineRow row = PatientPipelineService.row(facts(0, 0, 0, 0, null, false, false, null), TODAY);

        assertThat(row.stage()).isEqualTo("Lead");
        assertThat(row.source()).isEqualTo("Not recorded");
        assertThat(row.nextStep()).isEqualTo("Call to book first visit");
    }

    @Test
    void aBrokenOrUnscheduledAppointmentComesBeforeTheTreatmentPlan() {
        assertThat(PatientPipelineService.row(facts(5, 0, 2, 0, null, true, false, null), TODAY).nextStep())
                .isEqualTo("Reschedule broken appointment");
        assertThat(PatientPipelineService.row(facts(5, 0, 2, 0, null, false, true, null), TODAY).nextStep())
                .isEqualTo("On unscheduled list: call to book");
    }
}
