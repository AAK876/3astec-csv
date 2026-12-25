// Copyright 2026 Amr A. AlKhuffash
// SPDX-License-Identifier: Apache-2.0

import com._3astec.data.csv.CSVReader.CSVRecord;
import com._3astec.data.csv.CSVTable;
import com._3astec.data.csv.CSVWriter;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

public class SaveTest {

	public static void main(String[] args) throws Exception {
		Check.run("Changing and saving", SaveTest::test);
	}

	static void test(Path folder) throws Exception {
		Path file = folder.resolve("save.csv");
		closeSaves(file);
		savesOnlyChanges(file);
		removesRecords(file);
		keepsSpecialFiles(file);
		if (System.getProperty("os.name").startsWith("Windows")) keepsTheOldFileOnFailure(file);
		savesLargeTables(file);
	}

	private static void closeSaves(Path file) throws IOException {
		String before = "id,name,born\n1,Layla,\n2,Omar,1974-06-21\n3,Nadia,\n";
		Files.writeString(file, before);
		try (CSVTable table = CSVTable.load(file)) {
			CSVRecord first = table.next();
			CSVRecord changed = table.set(first, "born", LocalDate.of(1992, 3, 8));
			Check.equal("set() gives the new version", LocalDate.of(1992, 3, 8), changed.value("born"));
			table.set(first, "name", "Al, \"L\""); // the older version: the date must be kept
			table.remove(table.next());
			Check.equal("next() after remove()", 3L, table.next().value("id"));
			CSVRecord added = table.add(4, "0123456789", null);
			Check.equal("an added record is handed out", added, table.next());
			table.set(added, "name", "0123");
			Check.equal("nothing is written before close()", before, Check.contents(file));
		}
		Check.equal("close() writes", "id,name,born|1,\"Al, \"\"L\"\"\",1992-03-08|3,Nadia,|4,0123,|", Check.contents(file));
		Check.equal("no temporary file is left", false, Files.exists(temporary(file)));
	}

	private static void savesOnlyChanges(Path file) throws IOException {
		Files.writeString(file, "a,b\n1,2\n");
		try (CSVTable table = CSVTable.load(file)) {
			table.next();
		}
		Check.equal("a table without changes is not written", "a,b\n1,2\n", Check.contents(file));

		CSVTable table = CSVTable.load(file);
		table.set(table.next(), "b", 5);
		table.save();
		Check.equal("save() writes", "a,b|1,5|", Check.contents(file));
		Files.writeString(file, "marker\n");
		table.close();
		Check.equal("close() after save() does nothing", "marker\n", Check.contents(file));

		Files.writeString(file, "a,b\n1,2\n");
		try (CSVTable interrupted = CSVTable.load(file)) {
			interrupted.add(3, 4);
			throw new IllegalStateException("stop");
		} catch (IllegalStateException e) {
			Check.equal("changes before an error are saved", "a,b|1,2|3,4|", Check.contents(file));
		}
	}

	private static void removesRecords(Path file) throws IOException {
		Files.writeString(file, "a\n1\n2\n");
		CSVTable table = CSVTable.load(file);
		CSVRecord last = table.records().get(1);
		List<CSVRecord> batch = table.nextBatch(2);
		table.remove(last);
		CSVRecord added = table.add(9);
		Check.equal("a batch does not change afterwards", 2, batch.size());
		Check.equal("a number is not used again", true, added.lineNumber() > last.lineNumber());
		Check.fails("set() on a removed record", IllegalArgumentException.class, "not in the table", () -> table.set(last, "a", 1));
		Check.fails("remove() twice", IllegalArgumentException.class, "not in the table", () -> {
			table.remove(last);
			return null;
		});
		Check.fails("unknown column", IllegalArgumentException.class, "no column named", () -> table.set(added, "zz", 1));
		Check.fails("too many values", IllegalArgumentException.class, "2 values for 1", () -> table.add(1, 2));
		Check.equal("remaining()", 1, table.remaining());
		table.remove(added);
		table.remove(table.records().get(0));
		table.close();
		Check.equal("everything removed", "a|", Check.contents(file));

		try (CSVTable empty = CSVTable.load(file)) {
			empty.add((Object) null);
			empty.add("x");
		}
		Check.equal("records added to an empty table", 2, CSVTable.load(file).records().size());
	}

	private static void keepsSpecialFiles(Path file) throws IOException {
		Files.writeString(file, "x;;\n1;left;right\n\"a\nb\";\u0647\u0628\u0629;c,d\n");
		CSVTable table = CSVTable.load(file, ';');
		table.set(table.next(), "x", 7);
		table.save();
		Check.equal("columns with the same name, line breaks and Arabic",
				"x;;|7;left;right|\"a\nb\";\u0647\u0628\u0629;c,d|", Check.contents(file));
	}

	/** Windows does not replace a file that a program such as Excel has open. Other systems do. */
	private static void keepsTheOldFileOnFailure(Path file) throws IOException {
		Files.writeString(file, "a\n1\n");
		CSVTable table = CSVTable.load(file);
		table.set(table.next(), "a", 2);
		try (RandomAccessFile open = new RandomAccessFile(file.toFile(), "rw")) {
			Check.fails("file open in another program", IOException.class, "open in Excel", () -> {
				table.close();
				return null;
			});
		}
		Check.equal("the old file is kept", "a\n1\n", Check.contents(file));
		Check.equal("no temporary file is left after a failure", false, Files.exists(temporary(file)));
		table.close();
		Check.equal("saving again works", "a|2|", Check.contents(file));
	}

	private static void savesLargeTables(Path file) throws IOException {
		int count = 100_000;
		try (CSVWriter writer = new CSVWriter(file, List.of("id", "v"))) {
			for (int i = 0; i < count; i++) writer.writeRow(i, "x");
		}
		try (CSVTable table = CSVTable.load(file)) {
			CSVRecord record;
			while ((record = table.next()) != null) table.set(record, "v", 1);
		}
		Check.equal("100,000 changed records", (long) count,
				CSVTable.load(file).records().stream().filter(r -> r.value("v").equals(1L)).count());
	}

	private static Path temporary(Path file) {
		return file.resolveSibling(file.getFileName() + ".tmp");
	}
}
