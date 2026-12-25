// Copyright 2026 Amr A. AlKhuffash
// SPDX-License-Identifier: Apache-2.0

import com._3astec.data.csv.CSV;
import com._3astec.data.csv.CSVReader.CSVRecord;
import com._3astec.data.csv.CSVReader.Field;
import com._3astec.data.csv.CSVTable;
import com._3astec.data.csv.CSVWriter;
import java.io.IOException;
import java.io.Reader;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Queue;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;

public class WriterTableTest {

	public static void main(String[] args) throws Exception {
		Check.run("Writing and batches", WriterTableTest::test);
	}

	static void test(Path folder) throws Exception {
		Path file = folder.resolve("write.csv");
		keepsValues(file);
		keepsRandomText(file);
		refusesWrongRows(file);
		handsOutRecords(file);
		handsOutEachRecordOnce(file);
	}

	private static List<List<String>> texts(List<CSVRecord> records) {
		return records.stream().map(r -> r.fields().stream().map(Field::text).toList()).toList();
	}

	private static void keepsValues(Path file) throws IOException {
		Object[] values = {7L, new BigDecimal("12.50"), true, LocalDate.of(2026, 12, 10), LocalTime.of(9, 0),
			LocalDateTime.of(2026, 12, 10, 9, 25, 30), null, "a,b", "say \"hi\"", "one\ntwo", " padded ",
			"\u0647\u0628\u0629", "0123456789", "\"", "x;y"};
		List<String> columns = new ArrayList<>();
		for (int i = 0; i < values.length; i++) columns.add("c" + i);
		for (char delimiter : new char[] {',', ';', '\t'}) {
			try (CSVWriter writer = new CSVWriter(file, columns, delimiter)) {
				writer.writeRow(values);
			}
			CSVTable table = CSVTable.load(file, delimiter);
			Check.equal("columns", columns, table.columns());
			CSVRecord record = table.next();
			for (int i = 0; i < values.length; i++) {
				Check.equal("delimiter " + (int) delimiter + ", value " + i, values[i], record.value("c" + i));
			}
		}

		try (CSVWriter writer = new CSVWriter(file, List.of("n"))) {
			for (Object value : new Object[] {1e10, 0.1f, new BigDecimal("1E+3"), 5, null, "end"}) {
				writer.writeRow(value);
			}
		}
		Check.equal("numbers, and an empty value in the only column",
				List.of(List.of("10000000000"), List.of("0.1"), List.of("1000"), List.of("5"), List.of(""), List.of("end")),
				texts(CSVTable.load(file).records()));
	}

	/** Random text with every special character must come back the same, through both parsers. */
	private static void keepsRandomText(Path file) throws IOException {
		String characters = "ab ,;\"\n\t0-.\u0647\u00E9";
		Random random = new Random(1);
		List<String> columns = List.of("w", "x", "y", "z");
		List<List<String>> rows = new ArrayList<>();
		for (int i = 0; i < 2_000; i++) {
			List<String> row = new ArrayList<>();
			for (int c = 0; c < columns.size(); c++) {
				StringBuilder text = new StringBuilder();
				for (int length = random.nextInt(8); length > 0; length--) {
					text.append(characters.charAt(random.nextInt(characters.length())));
				}
				row.add(text.toString());
			}
			rows.add(row);
		}

		CSVTable.write(file, columns, rows);
		CSVTable table = CSVTable.load(file);
		Check.equal("random text, CSVTable", rows, texts(table.records()));

		Path copy = file.resolveSibling("copy.csv");
		try (CSVWriter writer = new CSVWriter(copy, columns)) {
			List<CSVRecord> batch;
			while (!(batch = table.nextBatch(3)).isEmpty()) writer.writeRecords(batch);
		}
		List<List<String>> parsed;
		try (Reader reader = Files.newBufferedReader(copy)) {
			parsed = CSV.parse(reader);
		}
		Check.equal("random text, CSV", rows, parsed.subList(1, parsed.size()));

		try (CSVWriter writer = new CSVWriter(copy, List.of("z", "w"))) {
			for (CSVRecord record : table.records()) writer.writeRecord(record);
		}
		Check.equal("fewer columns in another order", rows.stream().map(r -> List.of(r.get(3), r.get(0))).toList(),
				texts(CSVTable.load(copy).records()));
	}

	private static void refusesWrongRows(Path file) {
		Check.fails("wrong number of values", IllegalArgumentException.class, "", () -> {
			try (CSVWriter writer = new CSVWriter(file, List.of("a", "b"))) {
				writer.writeRow(1);
			}
			return null;
		});
		Check.fails("no columns", IllegalArgumentException.class, "", () -> new CSVWriter(file, List.of()));
	}

	private static void handsOutRecords(Path file) throws IOException {
		try (CSVWriter writer = new CSVWriter(file, List.of("id"))) {
			for (int i = 1; i <= 10; i++) writer.writeRow(i);
		}
		CSVTable table = CSVTable.load(file);
		Check.equal("next()", 1L, table.next().value("id"));
		Check.equal("nextBatch()", List.of(List.of("2"), List.of("3"), List.of("4"), List.of("5")), texts(table.nextBatch(4)));
		Check.equal("remaining()", 5, table.remaining());
		Check.equal("last batch is smaller", 5, table.nextBatch(Integer.MAX_VALUE).size());
		Check.equal("batch at the end", List.of(), table.nextBatch(3));
		Check.equal("next() at the end", null, table.next());
		table.reset();
		Check.equal("reset()", 1L, table.next().value("id"));
		Check.equal("records()", 10, table.records().size());
		Check.fails("batch of 0", IllegalArgumentException.class, "", () -> table.nextBatch(0));

		new CSVWriter(file, List.of("id")).close();
		CSVTable empty = CSVTable.load(file);
		Check.equal("only a header: columns", List.of("id"), empty.columns());
		Check.equal("only a header: next()", null, empty.next());
		Check.equal("only a header: nextBatch()", 0, empty.nextBatch(5).size());
	}

	private static void handsOutEachRecordOnce(Path file) throws Exception {
		int count = 100_000;
		try (CSVWriter writer = new CSVWriter(file, List.of("id"))) {
			for (int i = 0; i < count; i++) writer.writeRow(i);
		}
		CSVTable table = CSVTable.load(file);
		Queue<Object> seen = new ConcurrentLinkedQueue<>();
		List<Thread> threads = new ArrayList<>();
		for (int i = 0; i < 4; i++) {
			boolean single = i % 2 == 0;
			Thread thread = new Thread(() -> {
				if (single) {
					CSVRecord record;
					while ((record = table.next()) != null) seen.add(record.value("id"));
				} else {
					List<CSVRecord> batch;
					while (!(batch = table.nextBatch(7)).isEmpty()) {
						for (CSVRecord record : batch) seen.add(record.value("id"));
					}
				}
			});
			threads.add(thread);
			thread.start();
		}
		for (Thread thread : threads) thread.join();
		Check.equal("4 threads: records handed out", count, seen.size());
		Check.equal("4 threads: none twice", count, new HashSet<>(seen).size());
	}
}
