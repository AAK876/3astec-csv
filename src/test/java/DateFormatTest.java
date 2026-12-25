// Copyright 2026 Amr A. AlKhuffash
// SPDX-License-Identifier: Apache-2.0

import com._3astec.data.csv.CSVReader;
import com._3astec.data.csv.CSVReader.CSVRecord;
import com._3astec.data.csv.CSVTable;
import com._3astec.data.csv.CSVWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

public class DateFormatTest {

	private static final String US = "MM/dd/yyyy HH:mm:ss";
	private static final LocalDate DAY = LocalDate.of(2018, 2, 27);

	public static void main(String[] args) throws Exception {
		Check.run("Date formats", DateFormatTest::test);
	}

	static void test(Path folder) throws Exception {
		Path file = folder.resolve("dates.csv");
		readsDates(file);
		refusesUnclearFormats(file);
		writesInTheSameFormat(file);
		handlesManyDates(file);
	}

	/** Reads one value with these formats. A value that fits none of them must stay text. */
	private static void reads(Path file, Object expected, String text, String... formats) throws IOException {
		Files.writeString(file, "v,z\n\"" + text + "\",0\n");
		CSVRecord record = CSVReader.readAll(file, formats).get(0);
		String what = "'" + text + "' as " + List.of(formats);
		Check.equal(what, expected, record.value("v"));
		Check.equal(what + ", text kept", text, record.text("v"));
	}

	private static void readsDates(Path file) throws IOException {
		reads(file, LocalDateTime.of(2018, 1, 2, 12, 51, 29), "01/02/2018 12:51:29", US);
		reads(file, LocalDateTime.of(2018, 1, 2, 0, 0), "01/02/2018 00:00:00", US);
		reads(file, DAY, " 27/02/2018 ", "dd/MM/yyyy");
		reads(file, LocalDate.of(2024, 2, 29), "29/02/2024", "dd/MM/yyyy");
		reads(file, LocalDate.of(2018, 2, 7), "7/2/2018", "d/M/yyyy");
		reads(file, LocalDate.of(2018, 2, 7), "07/02/2018", "d/M/yyyy");
		reads(file, DAY, "27-FEB-2018", "dd-MMM-yyyy");
		reads(file, DAY, "Feb 27, 2018", "MMM d, yyyy");
		reads(file, LocalTime.of(14, 19), "02:19 PM", "hh:mm a");
		reads(file, DAY, "20180227", "yyyyMMdd");
		reads(file, 20180227L, "20180227");
		reads(file, DAY, "27.02.2018", "dd.MM.uuuu");
		reads(file, DAY, "27/02/18", "dd/MM/yy");

		// values that do not fit
		reads(file, "13/02/2018 12:00:00", "13/02/2018 12:00:00", US);
		reads(file, "30/02/2018", "30/02/2018", "dd/MM/yyyy");
		reads(file, "27/02/2018 x", "27/02/2018 x", "dd/MM/yyyy");
		reads(file, "7/2/2018", "7/2/2018", "dd/MM/yyyy");
		reads(file, "01/02/2018", "01/02/2018");

		// other types, and more than one format
		reads(file, DAY, "2018-02-27", US);
		reads(file, 5L, "5", US);
		reads(file, null, "", US);
		reads(file, DAY, "27/02/2018", US, "dd/MM/yyyy");
		reads(file, LocalDate.of(2018, 1, 2), "01/02/2018", "MM/dd/yyyy", "dd/MM/yyyy");

		// capitals
		reads(file, DAY, "27/02/2018", "DD/MM/YYYY");
		reads(file, LocalDate.of(2018, 2, 1), "01/02/2018", "DD/MM/YYYY");
		reads(file, "31/02/2018", "31/02/2018", "DD/MM/YYYY");
		reads(file, LocalDate.of(2018, 12, 31), "31/12/2018", "DD/MM/YYYY");
		reads(file, LocalDateTime.of(2018, 2, 27, 14, 19, 22), "27/02/2018 14:19:22", "DD/MM/YYYY HH:mm:ss");
		reads(file, LocalDate.of(2018, 2, 7), "7/2/18", "D/M/YY");
		reads(file, DAY, "02/27/2018", "MM/DD/YYYY");
		reads(file, DAY, "2018-058", "yyyy-DDD"); // DDD is still the day of the year
		reads(file, DAY, "D 27 Y 2018 '02", "'D' DD 'Y' YYYY ''MM");
	}

	private static void refusesUnclearFormats(Path file) {
		String[] formats = {"DD/MM/YYYY HH:MM:SS", "DD/MM/YYYY hh:mm", "MM/dd/yyyy hh:mm:ss", "mm/dd/yyyy",
			"yyyy-MM", "", ";", "hello", "dd/MM/yyyy z", "MM/dd"};
		for (String format : formats) {
			Check.fails("format '" + format + "'", IllegalArgumentException.class, "'" + format + "' is not",
					() -> CSVTable.load(file, format));
		}
	}

	private static void writesInTheSameFormat(Path file) throws IOException {
		Files.writeString(file, "id;at;day\n1;01/02/2018 12:51:29;02/27/2018\n2;;\n");
		try (CSVTable table = CSVTable.load(file, ';', US, "MM/dd/yyyy")) {
			table.next();
			CSVRecord second = table.next();
			CSVRecord changed = table.set(second, "at", LocalDateTime.of(2026, 12, 25, 0, 0));
			Check.equal("value after set()", LocalDateTime.of(2026, 12, 25, 0, 0), changed.value("at"));
			table.set(second, "day", LocalDate.of(1992, 3, 8));
			table.add(3, LocalDateTime.of(2026, 1, 2, 3, 4, 5, 999), "x");
		}
		Check.equal("written in the format of the file", "id;at;day|1;01/02/2018 12:51:29;02/27/2018|"
				+ "2;12/25/2026 00:00:00;03/08/1992|3;01/02/2026 03:04:05;x|", Check.contents(file));

		Files.writeString(file, "a,b\n1,2\n");
		try (CSVTable table = CSVTable.load(file, "dd/MM/yy")) {
			CSVRecord record = table.next();
			table.set(record, "a", LocalDate.of(1992, 3, 8));
			table.set(record, "b", DAY);
		}
		Check.equal("yy never changes the century", "a,b|1992-03-08,27/02/18|", Check.contents(file));

		try (CSVTable table = CSVTable.load(file, US)) {
			table.set(table.next(), "a", DAY);
		}
		Check.equal("no format for a date without a time", "a,b|2018-02-27,27/02/18|", Check.contents(file));

		Files.writeString(file, "a\n01/02/2018\n");
		try (CSVTable table = CSVTable.load(file, "DD/MM/YYYY")) {
			table.set(table.next(), "a", LocalDate.of(2018, 12, 31));
			table.add(LocalDate.of(2026, 1, 9));
		}
		Check.equal("capitals", "a|31/12/2018|09/01/2026|", Check.contents(file));
	}

	/** The same random moments, written month first and day first, must be read as the same values. */
	private static void handlesManyDates(Path file) throws IOException {
		Random random = new Random(1);
		List<Object> moments = new ArrayList<>();
		for (int i = 0; i < 5_000; i++) {
			moments.add(LocalDateTime.of(1950, 1, 1, 0, 0).plusSeconds(random.nextLong(3_000_000_000L)));
		}
		for (boolean dayFirst : new boolean[] {false, true}) {
			try (CSVWriter writer = new CSVWriter(file, List.of("at"))) {
				for (Object moment : moments) {
					LocalDateTime t = (LocalDateTime) moment;
					int first = dayFirst ? t.getDayOfMonth() : t.getMonthValue();
					int second = dayFirst ? t.getMonthValue() : t.getDayOfMonth();
					writer.writeRow(String.format("%02d/%02d/%04d %02d:%02d:%02d",
							first, second, t.getYear(), t.getHour(), t.getMinute(), t.getSecond()));
				}
			}
			String format = dayFirst ? "DD/MM/YYYY HH:mm:ss" : US;
			List<CSVRecord> records = CSVReader.readAll(file, format);
			Check.equal("5,000 dates as " + format, moments, records.stream().map(r -> r.value("at")).toList());
			CSVTable table = CSVTable.load(file, format);
			table.save();
			Check.equal("unchanged after saving as " + format, records, CSVReader.readAll(file, format));
		}
	}
}
