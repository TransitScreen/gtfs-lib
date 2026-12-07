package com.conveyal.gtfs.loader;

import com.conveyal.gtfs.TestUtils;
import com.conveyal.gtfs.dto.CalendarDTO;
import com.conveyal.gtfs.dto.ScheduleExceptionDTO;
import com.conveyal.gtfs.util.InvalidNamespaceException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static com.conveyal.gtfs.GTFS.makeSnapshot;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Actionfigure: checks the calendar_dates.txt rows written when an editor feed (fromEditor = true) with schedule
 * exceptions is exported. Every test uses the same three calendars (weekday, Saturday and Sunday, all running through
 * December 2024) and one exception on Wednesday 2024-12-25.
 */
public class ScheduleExceptionExportTest {
    private static final String WEEKDAY = "weekday";
    private static final String SATURDAY = "saturday";
    private static final String SUNDAY = "sunday";
    private static final String START_DATE = "20241201";
    private static final String END_DATE = "20241231";
    /** A Wednesday, within every calendar's date range. */
    private static final String EXCEPTION_DATE = "20241225";

    private static final ObjectMapper mapper = new ObjectMapper();
    private static String testDBName;
    private static DataSource testDataSource;
    private static String testNamespace;

    @BeforeAll
    public static void setUpClass() throws SQLException, IOException, InvalidNamespaceException {
        testDBName = TestUtils.generateNewDB();
        testDataSource = TestUtils.createTestDataSource(String.format("jdbc:postgresql://localhost/%s", testDBName));
        try (Connection connection = testDataSource.getConnection()) {
            connection.createStatement().execute(JdbcGtfsLoader.getCreateFeedRegistrySQL());
            connection.commit();
        }
        // An empty editor feed, as datatools-server creates when a feed is opened in the editor.
        testNamespace = makeSnapshot(null, testDataSource, false).uniqueIdentifier;
        createCalendar(WEEKDAY, 1, 1, 1, 1, 1, 0, 0);
        createCalendar(SATURDAY, 0, 0, 0, 0, 0, 1, 0);
        createCalendar(SUNDAY, 0, 0, 0, 0, 0, 0, 1);
    }

    @AfterAll
    public static void tearDownClass() {
        TestUtils.dropDB(testDBName);
    }

    /**
     * A day-of-week exception (here, run the Sunday schedule) replaces the day's service: calendars that run on that
     * day of the week are added, and every other calendar is removed.
     */
    @Test
    void dayOfWeekExemplarGeneratesCalendarDates() throws Exception {
        ScheduleExceptionDTO exception = new ScheduleExceptionDTO();
        exception.name = "Christmas (Sunday schedule)";
        exception.exemplar = 6; // SUNDAY
        exception.dates = new String[]{EXCEPTION_DATE};

        assertThat(exportCalendarDatesWith(exception), equalTo(rows(
            row(WEEKDAY, 2),
            row(SATURDAY, 2),
            row(SUNDAY, 1)
        )));
    }

    /**
     * A No Service exception removes every calendar on its dates.
     */
    @Test
    void noServiceExemplarSuppressesAllCalendars() throws Exception {
        ScheduleExceptionDTO exception = new ScheduleExceptionDTO();
        exception.name = "Christmas (no service)";
        exception.exemplar = 7; // NO_SERVICE
        exception.dates = new String[]{EXCEPTION_DATE};

        assertThat(exportCalendarDatesWith(exception), equalTo(rows(
            row(WEEKDAY, 2),
            row(SATURDAY, 2),
            row(SUNDAY, 2)
        )));
    }

    /**
     * A swap exception only affects the calendars it names; the weekday calendar gets no row.
     */
    @Test
    void swapExemplarOnlyAffectsNamedCalendars() throws Exception {
        ScheduleExceptionDTO exception = new ScheduleExceptionDTO();
        exception.name = "Christmas (swap)";
        exception.exemplar = 9; // SWAP
        exception.removed_service = new String[]{SATURDAY};
        exception.added_service = new String[]{SUNDAY};
        exception.dates = new String[]{EXCEPTION_DATE};

        assertThat(exportCalendarDatesWith(exception), equalTo(rows(
            row(SATURDAY, 2),
            row(SUNDAY, 1)
        )));
    }

    /**
     * Dates outside a calendar's date range are never written, so a day-of-week exception on a date no calendar
     * covers writes nothing.
     */
    @Test
    void dayOfWeekExemplarOutsideCalendarRangesWritesNothing() throws Exception {
        ScheduleExceptionDTO exception = new ScheduleExceptionDTO();
        exception.name = "New Year (Sunday schedule)";
        exception.exemplar = 6; // SUNDAY
        exception.dates = new String[]{"20250101"};

        assertThat(exportCalendarDatesWith(exception), equalTo(rows()));
    }

    /**
     * Two exceptions that write the same row (here, both say Saturday doesn't run) don't stop the export: the row is
     * written once.
     */
    @Test
    void identicalRowsFromTwoExceptionsAreWrittenOnce() throws Exception {
        ScheduleExceptionDTO swap = new ScheduleExceptionDTO();
        swap.name = "Christmas (no Saturday service)";
        swap.exemplar = 9; // SWAP
        swap.removed_service = new String[]{SATURDAY};
        swap.dates = new String[]{EXCEPTION_DATE};
        ScheduleExceptionDTO noService = new ScheduleExceptionDTO();
        noService.name = "Christmas (no service)";
        noService.exemplar = 7; // NO_SERVICE
        noService.dates = new String[]{EXCEPTION_DATE};

        assertThat(exportCalendarDatesWith(swap, noService), equalTo(rows(
            row(WEEKDAY, 2),
            row(SATURDAY, 2),
            row(SUNDAY, 2)
        )));
    }

    /**
     * Two exceptions that disagree about a calendar on the same date (one says it runs, the other says it doesn't)
     * fail the export, with a message naming the date, the calendar and both exceptions.
     */
    @Test
    void conflictingRowsFailWithClearMessage() throws Exception {
        ScheduleExceptionDTO swap = new ScheduleExceptionDTO();
        swap.name = "Christmas (Saturday service)";
        swap.exemplar = 9; // SWAP
        swap.added_service = new String[]{SATURDAY};
        swap.dates = new String[]{EXCEPTION_DATE};
        ScheduleExceptionDTO noService = new ScheduleExceptionDTO();
        noService.name = "Christmas (no service)";
        noService.exemplar = 7; // NO_SERVICE
        noService.dates = new String[]{EXCEPTION_DATE};

        String fatalException = exportWith(swap, noService).fatalException;

        assertNotNull(fatalException, "Export should fail");
        assertThat(fatalException, containsString(
            "Conflicting schedule exceptions on 2024-12-25 for calendar \"" + SATURDAY + "\""
        ));
        // The exceptions are read in no particular order, so either one can be named first.
        assertThat(fatalException, containsString("\"" + swap.name + "\" says it runs"));
        assertThat(fatalException, containsString("\"" + noService.name + "\" says it doesn't run"));
    }

    /**
     * Exports the feed with the given exceptions, checks the export succeeded, and returns the rows of the exported
     * calendar_dates.txt as "service_id,date,exception_type" strings.
     */
    private static Set<String> exportCalendarDatesWith(ScheduleExceptionDTO... exceptions) throws Exception {
        ExportResult export = exportWith(exceptions);
        assertNull(export.fatalException, "Export failed: " + export.fatalException);
        return export.calendarDates;
    }

    /** The outcome of an export: its error, if it failed, and the rows of its calendar_dates.txt. */
    private static class ExportResult {
        String fatalException;
        Set<String> calendarDates;
    }

    /**
     * Saves the exceptions in the editor feed and exports the feed as datatools-server does for an editor snapshot.
     * The exceptions are deleted again afterwards, so each test starts with none.
     */
    private static ExportResult exportWith(ScheduleExceptionDTO... exceptions) throws Exception {
        List<Integer> exceptionIds = new ArrayList<>();
        File exportFile = File.createTempFile("schedule-exception-export", ".zip");
        try {
            for (ScheduleExceptionDTO exception : exceptions) {
                String output = new JdbcTableWriter(Table.SCHEDULE_EXCEPTIONS, testDataSource, testNamespace)
                    .create(mapper.writeValueAsString(exception), true);
                exceptionIds.add(mapper.readValue(output, ScheduleExceptionDTO.class).id);
            }
            FeedLoadResult result = new JdbcGtfsExporter(
                testNamespace, exportFile.getAbsolutePath(), testDataSource, true, false
            ).exportTables();
            ExportResult export = new ExportResult();
            export.fatalException = result.fatalException;
            export.calendarDates = result.fatalException == null ? readCalendarDates(exportFile) : null;
            return export;
        } finally {
            for (Integer exceptionId : exceptionIds) {
                new JdbcTableWriter(Table.SCHEDULE_EXCEPTIONS, testDataSource, testNamespace).delete(exceptionId, true);
            }
            exportFile.delete();
        }
    }

    /**
     * Reads calendar_dates.txt from an exported zip. Returns no rows if the export didn't write the file.
     */
    private static Set<String> readCalendarDates(File zip) throws IOException {
        Set<String> rows = new HashSet<>();
        try (ZipFile zipFile = new ZipFile(zip)) {
            ZipEntry entry = zipFile.getEntry("calendar_dates.txt");
            if (entry == null) return rows;
            try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(zipFile.getInputStream(entry), StandardCharsets.UTF_8)
            )) {
                List<String> header = Arrays.asList(reader.readLine().split(","));
                int serviceIdIndex = header.indexOf("service_id");
                int dateIndex = header.indexOf("date");
                int exceptionTypeIndex = header.indexOf("exception_type");
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.trim().isEmpty()) continue;
                    String[] values = line.split(",");
                    rows.add(String.join(",", values[serviceIdIndex], values[dateIndex], values[exceptionTypeIndex]));
                }
            }
        }
        return rows;
    }

    private static String row(String serviceId, int exceptionType) {
        return String.join(",", serviceId, EXCEPTION_DATE, String.valueOf(exceptionType));
    }

    private static Set<String> rows(String... rows) {
        return new HashSet<>(Arrays.asList(rows));
    }

    private static void createCalendar(
        String serviceId, int monday, int tuesday, int wednesday, int thursday, int friday, int saturday, int sunday
    ) throws IOException, SQLException, InvalidNamespaceException {
        CalendarDTO calendar = new CalendarDTO();
        calendar.service_id = serviceId;
        calendar.monday = monday;
        calendar.tuesday = tuesday;
        calendar.wednesday = wednesday;
        calendar.thursday = thursday;
        calendar.friday = friday;
        calendar.saturday = saturday;
        calendar.sunday = sunday;
        calendar.start_date = START_DATE;
        calendar.end_date = END_DATE;
        new JdbcTableWriter(Table.CALENDAR, testDataSource, testNamespace)
            .create(mapper.writeValueAsString(calendar), true);
    }
}
