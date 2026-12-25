// Copyright 2026 Amr A. AlKhuffash
// SPDX-License-Identifier: Apache-2.0

import com._3astec.data.csv.CSVReader;
import com._3astec.data.csv.CSVReader.CSVRecord;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;

public class ReaderTest {

	public static void main(String[] args) throws Exception {
		Check.run("Reading", ReaderTest::test);
	}

	static void test(Path folder) throws Exception {
		Path file = folder.resolve("read.csv");
		detectsTypes();
		convertsValues(file);
		readsQuotedText(file);
		reportsMistakes(file);
	}

	private static void detectsTypes() {
		String[][] types = {
			{"", "EMPTY"}, {"  ", "EMPTY"},
			{"0", "INTEGER"}, {"42", "INTEGER"}, {" 42 ", "INTEGER"}, {"-7", "INTEGER"},
			{"999999999999999999", "INTEGER"}, {"-999999999999999999", "INTEGER"},
			{"1234567890123456789", "TEXT"}, {"0123456789", "TEXT"}, {"+15550100", "TEXT"},
			{"12.50", "DECIMAL"}, {"-0.5", "DECIMAL"}, {"0.0", "DECIMAL"},
			{"00.5", "TEXT"}, {"5.", "TEXT"}, {"-.5", "TEXT"}, {".5", "TEXT"}, {"-", "TEXT"},
			{"1.2.3", "TEXT"}, {"1e5", "TEXT"}, {"12-inch", "TEXT"},
			{"true", "BOOLEAN"}, {"FALSE", "BOOLEAN"}, {"yes", "TEXT"},
			{"2026-12-10", "DATE"}, {"2024-02-29", "DATE"}, {"0000-01-01", "DATE"},
			{"2026-02-29", "TEXT"}, {"2026-13-01", "TEXT"}, {"2026-00-10", "TEXT"},
			{"09:00", "TIME"}, {"23:59:59", "TIME"}, {"24:00", "TEXT"}, {"9:00", "TEXT"},
			{"2026-12-10T09:25:00", "DATE_TIME"}, {"2026-12-10 09:25", "DATE_TIME"},
			{"2026-12-10T", "TEXT"}, {"2026-12-10T25:00", "TEXT"},
			{"\u0661\u0662", "TEXT"}, {"\u0647\u0628\u0629", "TEXT"}, // Arabic digits and letters
		};
		for (String[] type : types) {
			Check.equal("type of '" + type[0] + "'", type[1], CSVReader.detectType(type[0]).name());
		}
	}

	private static void convertsValues(Path file) throws IOException {
		Files.writeString(file, "\uFEFFid,name,price,ok,d,t,dt,none\r\n\r\n"
				+ "7,\"Al, \"\"X\"\"\",12.50,TRUE,2026-12-10,09:00,2026-12-10 09:25,\r\n");
		List<CSVRecord> records = CSVReader.readAll(file);
		Check.equal("blank lines are skipped", 1, records.size());
		CSVRecord record = records.get(0);
		Check.equal("line number", 3, record.lineNumber());
		Check.equal("INTEGER", 7L, record.value("id"));
		Check.equal("TEXT", "Al, \"X\"", record.value("name"));
		Check.equal("DECIMAL", new BigDecimal("12.50"), record.value("price"));
		Check.equal("BOOLEAN", true, record.value("ok"));
		Check.equal("DATE", LocalDate.of(2026, 12, 10), record.value("d"));
		Check.equal("TIME", LocalTime.of(9, 0), record.value("t"));
		Check.equal("DATE_TIME", LocalDateTime.of(2026, 12, 10, 9, 25), record.value("dt"));
		Check.equal("EMPTY", null, record.value("none"));
	}

	private static void readsQuotedText(Path file) throws IOException {
		Files.writeString(file, "a,b\n\"one\ntwo \"\"q\"\"\n\nfour\",2\n\"\"\"start\",3\nlast,4");
		List<CSVRecord> records = CSVReader.readAll(file);
		Check.equal("line breaks in a value", "one\ntwo \"q\"\n\nfour", records.get(0).value("a"));
		Check.equal("line number after them", 6, records.get(1).lineNumber());
		Check.equal("value that starts with a quote", "\"start", records.get(1).value("a"));
		Check.equal("last line without a line break", 4L, records.get(2).value("b"));

		Files.writeString(file, "a;b\n1,5;2\n");
		try (CSVReader reader = new CSVReader(file, ';')) {
			CSVRecord record = reader.readRecord();
			Check.equal("other delimiter", "1,5", record.value("a"));
			Check.equal("other delimiter, second value", 2L, record.value("b"));
			Check.equal("end of the file", null, reader.readRecord());
		}
	}

	private static void reportsMistakes(Path file) throws IOException {
		String[][] mistakes = {
			{"", "is empty"},
			{"a,b\n1,2,3\n", "line 2: has 3 fields"},
			{"a,b\n1,2\n1\n", "line 3: has 1 fields"},
			{"a,b\n1,\"x\n3,4\n", "line 2: a quoted field is never closed"},
			{"a,b\n5\" pipe,2\n", "line 2: field 1"},
			{"a,b\n\"x\"y,2\n", "line 2: unexpected 'y'"},
		};
		for (String[] mistake : mistakes) {
			Files.writeString(file, mistake[0]);
			Check.fails(mistake[1], IOException.class, mistake[1], () -> CSVReader.readAll(file));
		}
		Files.write(file, new byte[] {'a', '\n', (byte) 0xE9, '\n'});
		Check.fails("other encoding", IOException.class, "not UTF-8", () -> CSVReader.readAll(file));
	}
}
