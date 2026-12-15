package dev.mahindra.tenantforge.export;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** How one value is written into the export CSV. */
class CsvCellTest {

    @Test
    void plainValuesAreWrittenAsTheyAre() {
        assertThat(ExportProcessor.cell("INV-001")).isEqualTo("INV-001");
        assertThat(ExportProcessor.cell("")).isEmpty();
    }

    @Test
    void commasQuotesAndLineBreaksAreQuoted() {
        assertThat(ExportProcessor.cell("Acme, Inc")).isEqualTo("\"Acme, Inc\"");
        assertThat(ExportProcessor.cell("The \"Best\" Bakery")).isEqualTo("\"The \"\"Best\"\" Bakery\"");
        assertThat(ExportProcessor.cell("line1\nline2")).isEqualTo("\"line1\nline2\"");
    }

    @Test
    void valuesASpreadsheetWouldRunAsAFormulaArePrefixedWithAQuote() {
        assertThat(ExportProcessor.cell("=HYPERLINK(\"http://x\")")).isEqualTo("\"'=HYPERLINK(\"\"http://x\"\")\"");
        assertThat(ExportProcessor.cell("+1+1")).isEqualTo("'+1+1");
        assertThat(ExportProcessor.cell("-2")).isEqualTo("'-2");
        assertThat(ExportProcessor.cell("@SUM(A1)")).isEqualTo("'@SUM(A1)");
        assertThat(ExportProcessor.cell("\tcmd")).isEqualTo("'\tcmd");
    }
}
