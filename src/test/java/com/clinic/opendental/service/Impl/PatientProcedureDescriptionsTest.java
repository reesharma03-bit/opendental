package com.clinic.opendental.service.Impl;

import com.clinic.opendental.model.ProcedureLog;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The Procedure column of Patients by procedure: descriptions, one per line, each once, newest first. */
class PatientProcedureDescriptionsTest {

    private static ProcedureLog proc(long patNum, String code, String descript, LocalDate date) {
        ProcedureLog pl = new ProcedureLog();
        pl.setPatNum(patNum);
        pl.setProcCode(code);
        pl.setDescript(descript);
        pl.setProcDate(date);
        return pl;
    }

    @Test
    void listsEachDescriptionOnceNewestFirstFallingBackToTheCode() {
        Map<Long, String> byPatient = PatientServiceImpl.procedureDescriptions(List.of(
                proc(7, "D0330", "panoramic radiographic image", LocalDate.of(2024, 1, 5)),
                proc(7, "D2740", "crown - porcelain/ceramic", LocalDate.of(2026, 3, 1)),
                proc(7, "D0330", "panoramic radiographic image", LocalDate.of(2025, 6, 1)),
                proc(7, "PERIOCHART", " ", LocalDate.of(2023, 2, 2)),
                proc(8, "D1110", "prophylaxis - adult", null)));

        assertThat(byPatient.get(7L)).isEqualTo(
                "Crown - porcelain/ceramic\nPanoramic radiographic image\nPERIOCHART");
        assertThat(byPatient.get(8L)).isEqualTo("Prophylaxis - adult");
    }
}
