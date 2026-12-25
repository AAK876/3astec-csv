// Copyright 2026 Amr A. AlKhuffash
// SPDX-License-Identifier: Apache-2.0

import com._3astec.data.csv.CSVReader;
import com._3astec.data.csv.CSVReader.CSVRecord;
import com._3astec.data.csv.CSVTable;
import com._3astec.data.csv.CSVWriter;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** While somebody reads or writes a file, everybody else must wait: threads and other programs. */
public class WaitingTest {

	private static final List<String> COLUMNS = List.of("i", "mark");
	private static final int ROWS = 400;

	/** Without arguments this is the test. With arguments it is another program that uses the file. */
	public static void main(String[] args) throws Exception {
		if (args.length == 0) {
			Check.run("Waiting for each other", WaitingTest::test);
			return;
		}
		Path file = Path.of(args[1]);
		switch (args[0]) {
			case "write" -> writeSlowly(file, Long.parseLong(args[2]));
			case "read" -> readSlowly(file, Long.parseLong(args[2]));
			case "mix" -> mix(file, args[2]);
			default -> throw new IllegalArgumentException(args[0]);
		}
	}

	private static void writeSlowly(Path file, long millis) throws Exception {
		try (CSVWriter writer = new CSVWriter(file, COLUMNS)) {
			fill(writer, 0, 100, "slow");
			System.out.println("ready");
			Thread.sleep(millis);
			fill(writer, 100, ROWS, "slow");
		}
	}

	private static void readSlowly(Path file, long millis) throws Exception {
		try (CSVReader reader = new CSVReader(file)) {
			reader.readRecord();
			System.out.println("ready");
			Thread.sleep(millis);
			int count = 1;
			while (reader.readRecord() != null) count++;
			System.out.println("rows " + count);
		}
	}

	/** Reads and writes in every possible way, and prints a line when it sees a half-written file. */
	private static void mix(Path file, String name) throws Exception {
		for (int i = 0; i < 40; i++) {
			String mark = name + i;
			String seen = "whole";
			switch (i % 5) {
				case 0 -> write(file, mark);
				case 1 -> {
					List<List<String>> rows = new ArrayList<>();
					for (int row = 0; row < ROWS; row++) rows.add(List.of("" + row, mark));
					CSVTable.write(file, COLUMNS, rows);
				}
				case 2 -> {
					CSVTable table = CSVTable.load(file);
					seen = inspect(table.records());
					CSVRecord record;
					while ((record = table.next()) != null) table.set(record, "mark", mark);
					table.save();
				}
				case 3 -> seen = inspect(CSVReader.readAll(file));
				default -> seen = CSVTable.read(file, COLUMNS).size() == ROWS ? "whole" : "rows missing";
			}
			if (!seen.equals("whole")) System.out.println(seen);
		}
	}

	private static void fill(CSVWriter writer, int from, int to, String mark) throws IOException {
		for (int i = from; i < to; i++) writer.writeRow(i, mark);
	}

	private static void write(Path file, String mark) throws IOException {
		try (CSVWriter writer = new CSVWriter(file, COLUMNS)) {
			fill(writer, 0, ROWS, mark);
		}
	}

	/** A whole file has every row, all with the mark of the same writer. */
	private static String inspect(List<CSVRecord> records) {
		Set<String> marks = new HashSet<>();
		for (CSVRecord record : records) marks.add(record.text("mark"));
		return records.size() == ROWS && marks.size() == 1 ? "whole" : records.size() + " rows by " + marks;
	}

	static void test(Path folder) throws Exception {
		Path file = folder.resolve("wait.csv");
		Callable<Void> write = () -> {
			write(file, "fast");
			return null;
		};
		Callable<Void> read = () -> {
			Check.equal("a read sees a whole file", "whole", inspect(CSVReader.readAll(file)));
			return null;
		};
		waitsForPrograms(file, write, read);
		waitsForThreads(file, write, read);
		tablesWait(file);
		staysWholeUnderLoad(file);
		freesTheFile(file, write, read);
		stopsWaiting(file, read);
		handlesOtherCases(folder, file);
	}

	private static BufferedReader outputOf(Process process) throws IOException {
		BufferedReader output = new BufferedReader(new InputStreamReader(process.getInputStream()));
		Check.equal("the other program has the file", "ready", output.readLine());
		return output;
	}

	private static void waitsForPrograms(Path file, Callable<Void> write, Callable<Void> read) throws Exception {
		for (String first : List.of("write", "read")) {
			for (Callable<Void> second : List.of(write, read)) {
				write.call();
				Process other = Check.start(WaitingTest.class, first, file, 900);
				BufferedReader output = outputOf(other);
				long start = System.nanoTime();
				second.call();
				long millis = (System.nanoTime() - start) / 1_000_000;
				String what = (second == write ? "write" : "read") + " during a " + first + " by another program";
				Check.equal(what + ", waited " + millis + " ms", true, millis >= 700);
				if (first.equals("read")) Check.equal("the reader was not disturbed", "rows " + ROWS, output.readLine());
				Check.equal("exit code", 0, other.waitFor());
			}
		}
	}

	private static void waitsForThreads(Path file, Callable<Void> write, Callable<Void> read) throws Exception {
		for (boolean firstWrites : new boolean[] {true, false}) {
			for (Callable<Void> second : List.of(write, read)) {
				write.call();
				AutoCloseable first = firstWrites ? new CSVWriter(file, COLUMNS) : new CSVReader(file);
				ExecutorService pool = Executors.newSingleThreadExecutor();
				Future<Void> waiting = pool.submit(second);
				Thread.sleep(250);
				Check.equal("another thread waits", false, waiting.isDone());
				if (first instanceof CSVWriter writer) fill(writer, 0, ROWS, "first");
				first.close();
				waiting.get(10, TimeUnit.SECONDS);
				pool.shutdown();
			}
		}
	}

	private static void tablesWait(Path file) throws Exception {
		CSVWriter writer = new CSVWriter(file, COLUMNS);
		fill(writer, 0, ROWS, "x");
		ExecutorService pool = Executors.newFixedThreadPool(4);
		List<Future<Integer>> reads = List.of(
				pool.submit(() -> CSVTable.load(file).records().size()),
				pool.submit(() -> CSVTable.read(file, COLUMNS).size()),
				pool.submit(() -> CSVReader.readAll(file).size()),
				pool.submit(() -> {
					try (CSVTable table = CSVTable.loadShared(file)) {
						return table.records().size();
					}
				}));
		Thread.sleep(300);
		for (Future<Integer> read : reads) Check.equal("every way of reading waits", false, read.isDone());
		writer.close();
		for (Future<Integer> read : reads) Check.equal("and then reads all", ROWS, read.get(10, TimeUnit.SECONDS));
		pool.shutdown();
	}

	private static void staysWholeUnderLoad(Path file) throws Exception {
		List<Process> others = new ArrayList<>();
		for (String name : List.of("A", "B", "C")) others.add(Check.start(WaitingTest.class, "mix", file, name));
		mix(file, "D");
		for (Process other : others) Check.equal("no half-written file", "", Check.output(other));
		Check.equal("whole at the end", "whole", inspect(CSVReader.readAll(file)));
	}

	private static void freesTheFile(Path file, Callable<Void> write, Callable<Void> read) throws Exception {
		CSVReader finished = new CSVReader(file);
		while (finished.readRecord() != null) {}
		write.call(); // free after the last record, although the reader is not closed yet
		Check.equal("reading on after the end", null, finished.readRecord());
		finished.close();
		finished.close();

		CSVReader elsewhere = new CSVReader(file);
		ExecutorService pool = Executors.newSingleThreadExecutor();
		pool.submit(() -> {
			elsewhere.close();
			return null;
		}).get();
		pool.shutdown();
		write.call(); // free after another thread closed the reader

		try (CSVReader open = new CSVReader(file)) {
			Check.fails("waiting for oneself", IllegalStateException.class, "still open in this thread", write);
		}

		Files.writeString(file, "a,\"b\"x\n");
		Check.fails("wrong header", IOException.class, "unexpected", () -> new CSVReader(file));
		write.call(); // free after an error in the constructor

		Process killed = Check.start(WaitingTest.class, "write", file, 60_000);
		outputOf(killed);
		killed.destroyForcibly().waitFor();
		write.call(); // free after the other program was stopped
		read.call();
	}

	private static void stopsWaiting(Path file, Callable<Void> read) throws Exception {
		CSVWriter writer = new CSVWriter(file, COLUMNS);
		Thread interrupted = new Thread(() ->
				Check.fails("interrupted", InterruptedIOException.class, "wait.csv", read));
		interrupted.start();
		Thread.sleep(150);
		interrupted.interrupt();
		interrupted.join(5_000);
		Check.equal("an interrupt ends the wait", false, interrupted.isAlive());

		// 5 minutes is too long for a test
		Field limit = Class.forName("com._3astec.data.csv.CSVReader$FileLocks").getDeclaredField("maxWaitMillis");
		limit.setAccessible(true);
		Object normal = limit.get(null);
		limit.set(null, 300L);
		Thread late = new Thread(() -> Check.fails("limit, for a thread", IOException.class, "Waited too long for wait.csv", read));
		late.start();
		late.join();
		writer.close();
		Process other = Check.start(WaitingTest.class, "write", file, 1_500);
		outputOf(other);
		Check.fails("limit, for a program", IOException.class, "Waited too long for wait.csv", read);
		other.waitFor();
		limit.set(null, normal);
		read.call();
	}

	private static void handlesOtherCases(Path folder, Path file) throws Exception {
		Path missing = folder.resolve("missing.csv");
		Check.fails("missing file", NoSuchFileException.class, "missing.csv", () -> new CSVReader(missing));
		Check.fails("wrong delimiter", IllegalArgumentException.class, "delimiter", () -> new CSVWriter(missing, COLUMNS, '"'));

		Path copy = folder.resolve("copy.csv");
		try (CSVReader reader = new CSVReader(file); CSVWriter writer = new CSVWriter(copy, COLUMNS)) {
			CSVRecord record;
			while ((record = reader.readRecord()) != null) writer.writeRecord(record);
		}
		Check.equal("two different files at once", "whole", inspect(CSVReader.readAll(copy)));

		try (CSVTable table = CSVTable.loadShared(file)) {
			write(file, "other");
			Check.equal("a shared table notices other writers", false, table.lock(table.records().get(5)));
		}
		Check.equal("nothing was made for the missing file", false, Files.exists(folder.resolve("missing.csv.lock")));
	}
}
