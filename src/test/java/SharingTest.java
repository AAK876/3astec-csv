// Copyright 2026 Amr A. AlKhuffash
// SPDX-License-Identifier: Apache-2.0

import com._3astec.data.csv.CSVReader;
import com._3astec.data.csv.CSVReader.CSVRecord;
import com._3astec.data.csv.CSVTable;
import com._3astec.data.csv.CSVWriter;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/** Several programs and threads change one file at the same time, and no change may get lost. */
public class SharingTest {

	/** Without arguments this is the test. With arguments it is another program that uses the file. */
	public static void main(String[] args) throws Exception {
		if (args.length == 0) {
			Check.run("Sharing between programs", SharingTest::test);
			return;
		}
		Path file = Path.of(args[1]);
		switch (args[0]) {
			case "jobs" -> doJobs(file, args[2]);
			case "count" -> count(file, Integer.parseInt(args[2]));
			case "hold" -> hold(file);
			default -> throw new IllegalArgumentException(args[0]);
		}
	}

	/** Does every job that is still new and prints its id, adds a record and removes one. */
	private static void doJobs(Path file, String name) throws Exception {
		AtomicInteger done = new AtomicInteger();
		try (CSVTable table = CSVTable.loadShared(file)) {
			do {
				table.processAll(3, record -> {
					String status = record.text("status");
					if (status.equals("new")) {
						table.set(record, "status", "done by " + name);
						System.out.println(record.text("id"));
						if (done.incrementAndGet() % 40 == 0) table.save();
					} else if (status.equals("remove by " + name)) {
						table.remove(record);
					} else {
						table.unlock(record);
					}
				});
				table.save();
				Thread.sleep(20);
			} while (table.remaining() > 0);
			table.add("extra", "from " + name, "x, \"y\"");
		}
	}

	/** Adds 1 to the same number, again and again. */
	private static void count(Path file, int times) throws Exception {
		int done = 0;
		while (done < times) {
			try (CSVTable table = CSVTable.loadShared(file)) {
				CSVRecord record = table.records().get(0);
				if (table.lock(record)) {
					table.set(record, "n", (Long) record.value("n") + 1);
					done++;
				} else {
					Thread.sleep(2);
				}
			}
		}
	}

	/** Keeps the first record locked until the process is stopped. */
	private static void hold(Path file) throws Exception {
		CSVTable table = CSVTable.loadShared(file);
		table.set(table.next(), "v", "never saved");
		System.out.println("ready");
		Thread.sleep(60_000);
	}

	static void test(Path folder) throws Exception {
		Path file = folder.resolve("share.csv");
		sharesJobs(file);
		losesNoUpdates(file);
		leavesOtherRecordsFree(file);
		twoTablesInOneProgram(file);
		reportsConflicts(file);
		processesWithThreads(file);
		sharesReaderAndWriter(file);
		locksManyRecords(file);
	}

	private static void sharesJobs(Path file) throws Exception {
		int jobs = 600;
		StringBuilder text = new StringBuilder("id,status,note\n");
		for (int i = 0; i < jobs; i++) text.append(i).append(",new,\"n\n").append(i).append("\"\n");
		for (String name : List.of("A", "B", "C")) text.append("r,remove by ").append(name).append(",z\n");
		text.append("same,keep,\nsame,keep,\n");
		Files.writeString(file, text);

		List<Process> programs = new ArrayList<>();
		for (String name : List.of("A", "B", "C")) programs.add(Check.start(SharingTest.class, "jobs", file, name));
		List<String> done = new ArrayList<>();
		for (Process program : programs) Check.output(program).lines().filter(s -> !s.isBlank()).forEach(done::add);
		Check.equal("no job is done twice", jobs, done.size());
		Check.equal("every job is done", jobs, new HashSet<>(done).size());

		List<CSVRecord> records = CSVReader.readAll(file);
		int inPlace = 0;
		for (int i = 0; i < jobs; i++) {
			CSVRecord record = records.get(i);
			if (record.text("id").equals("" + i) && record.text("note").equals("n\n" + i)
					&& record.text("status").startsWith("done by ")) inPlace++;
		}
		Check.equal("all marked as done, in the same order", jobs, inPlace);
		Check.equal("records with the same text are kept", 2L, records.stream().filter(r -> r.text("id").equals("same")).count());
		Set<String> added = new HashSet<>();
		for (CSVRecord record : records) if (record.text("id").equals("extra")) added.add(record.text("status"));
		Check.equal("each program added a record", Set.of("from A", "from B", "from C"), added);
		Check.equal("each program removed a record", jobs + 2 + 3, records.size());
	}

	private static void losesNoUpdates(Path file) throws Exception {
		Files.writeString(file, "n,other\n0,x\n");
		List<Process> programs = new ArrayList<>();
		for (int i = 0; i < 3; i++) programs.add(Check.start(SharingTest.class, "count", file, 60));
		for (Process program : programs) Check.equal("counting program", "", Check.output(program));
		Check.equal("3 programs added 1, 60 times each", 180L, CSVReader.readAll(file).get(0).value("n"));
	}

	private static void leavesOtherRecordsFree(Path file) throws Exception {
		Files.writeString(file, "k,v\na,1\nb,2\nc,3\n");
		Process holder = Check.start(SharingTest.class, "hold", file);
		BufferedReader output = new BufferedReader(new InputStreamReader(holder.getInputStream()));
		Check.equal("the other program has the record", "ready", output.readLine());
		try (CSVTable table = CSVTable.loadShared(file)) {
			CSVRecord first = table.records().get(0);
			Check.equal("lock() on its record", false, table.lock(first));
			Check.fails("set() on its record", IllegalStateException.class, "locked by another process", () -> table.set(first, "v", 9));
			Check.equal("next() passes over it", "b", table.next().text("k"));
			Check.equal("next() goes on", "c", table.next().text("k"));
			Check.equal("next() when only that one is left", null, table.next());
			Check.equal("remaining() counts it", 1, table.remaining());
			table.set(table.records().get(1), "v", 20);
			table.save();
			Check.equal("other records can be saved", "k,v|a,1|b,20|c,3|", Check.contents(file));

			holder.destroyForcibly().waitFor();
			CSVRecord freed = null;
			for (int i = 0; i < 100 && (freed = table.next()) == null; i++) Thread.sleep(20);
			Check.equal("free when the program is stopped", "a", freed == null ? null : freed.text("k"));
			Check.equal("nothing remains", 0, table.remaining());
		}
	}

	/** Two tables in one program behave like two programs. */
	private static void twoTablesInOneProgram(Path file) throws Exception {
		Files.writeString(file, "k,v\na,1\nb,2\nd,4\nd,4\n");
		CSVTable x = CSVTable.loadShared(file);
		CSVTable y = CSVTable.loadShared(file);
		CSVRecord xa = x.records().get(0);
		CSVRecord ya = y.records().get(0);
		CSVRecord yb = y.records().get(1);
		x.set(xa, "v", 10);
		Check.equal("a changed record is locked", false, y.lock(ya));
		Check.equal("the others are free", true, y.lock(yb));
		x.unlock(xa);
		Check.equal("unlock() keeps unsaved changes locked", false, y.lock(ya));
		x.save();
		Check.equal("an old copy cannot be locked", false, y.lock(ya));
		Check.fails("an old copy cannot be changed", IllegalStateException.class, "load the table again", () -> y.set(ya, "v", 5));
		y.set(yb, "v", 22);
		y.add("new", 5);
		y.save();
		Check.equal("the changes of both are kept", "k,v|a,10|b,22|d,4|d,4|new,5|", Check.contents(file));
		x.set(xa, "v", 11);
		x.set(xa, "k", "A");
		x.save();
		Check.equal("the same record again after saving", "k,v|A,11|b,22|d,4|d,4|new,5|", Check.contents(file));

		// x removes one of two equal records, so only one is left for y
		x.remove(x.records().get(2));
		x.save();
		Check.equal("first of two equal records", true, y.lock(y.records().get(2)));
		Check.equal("second of two equal records", false, y.lock(y.records().get(3)));
		y.set(y.records().get(2), "v", 44);
		y.remove(y.records().get(4));
		y.save();
		Check.equal("equal records", "k,v|A,11|b,22|d,44|", Check.contents(file));

		CSVRecord added = x.add("t", 1);
		x.set(added, "v", 2);
		x.remove(added);
		x.save();
		Check.equal("add() and then remove()", "k,v|A,11|b,22|d,44|", Check.contents(file));

		y.lock(y.records().get(1));
		y.close();
		y.close();
		x.close();
		try (CSVTable z = CSVTable.loadShared(file)) {
			Check.equal("close() frees the locks", true, z.lock(z.records().get(1)));
		}
		Check.fails("closed table", IllegalStateException.class, "is closed", y::next);
		Check.fails("lock() needs loadShared()", IllegalStateException.class, "loadShared", () -> CSVTable.load(file).lock(xa));
	}

	/** Another program, such as Excel, changes the file without using the locks. */
	private static void reportsConflicts(Path file) throws Exception {
		Files.writeString(file, "k,v\na,1\nb,2\n");
		CSVTable table = CSVTable.loadShared(file);
		table.set(table.next(), "v", 7);
		Files.writeString(file, "k,v\na,99\nb,2\n");
		Check.fails("the same record was changed", IOException.class, "does not use loadShared", () -> {
			table.save();
			return null;
		});
		Check.equal("the file is left alone", "k,v\na,99\nb,2\n", Check.contents(file));
		Check.equal("no temporary file is left", false, Files.exists(file.resolveSibling("share.csv.tmp")));
		Files.writeString(file, "k,v\nb,2\na,1\n");
		table.save();
		Check.equal("a record that moved is found", "k,v|b,2|a,7|", Check.contents(file));
		table.close();

		Files.writeString(file, "k,w\na,1\n");
		try (CSVTable other = CSVTable.loadShared(file)) {
			other.set(other.next(), "w", 2);
			Files.writeString(file, "k,v\na,1\n");
			Check.fails("the columns were changed", IOException.class, "columns", () -> {
				other.save();
				return null;
			});
			Files.writeString(file, "k,w\na,1\n");
		}
	}

	private static void processesWithThreads(Path file) throws Exception {
		int count = 20_000;
		try (CSVWriter writer = new CSVWriter(file, List.of("id", "v"))) {
			for (int i = 0; i < count; i++) writer.writeRow(i, 0);
		}
		try (CSVTable table = CSVTable.load(file)) {
			Set<String> threads = ConcurrentHashMap.newKeySet();
			int processed = table.processAll(4, record -> {
				threads.add(Thread.currentThread().getName());
				table.set(record, "v", (Long) record.value("id") * 2);
			});
			Check.equal("records processed", count, processed);
			Check.equal("no more than 4 threads", true, threads.size() <= 4);
		}
		Check.equal("every result is saved", true, CSVReader.readAll(file).stream()
				.allMatch(r -> (Long) r.value("v") == 2 * (Long) r.value("id")));

		CSVTable table = CSVTable.load(file);
		AtomicInteger ran = new AtomicInteger();
		Check.fails("error in the action", IllegalArgumentException.class, "record 500", () -> table.processAll(4, record -> {
			ran.incrementAndGet();
			if (record.text("id").equals("500")) throw new IllegalArgumentException("record 500");
		}));
		Check.equal("an error stops the work", true, ran.get() < count);
		Check.fails("checked error in the action", IllegalStateException.class, "Processing a record failed",
				() -> table.processAll(2, record -> {
					throw new Exception("x");
				}));
		Check.fails("no threads", IllegalArgumentException.class, "At least 1", () -> table.processAll(0, record -> {}));

		try (CSVTable slow = CSVTable.loadShared(file)) {
			Thread caller = new Thread(() -> Check.fails("interrupted", InterruptedException.class, "",
					() -> slow.processAll(2, record -> Thread.sleep(10_000))));
			long start = System.nanoTime();
			caller.start();
			Thread.sleep(300);
			caller.interrupt();
			caller.join();
			Check.equal("an interrupt stops the work", true, System.nanoTime() - start < 5_000_000_000L);
			Check.equal("locking still works afterwards", true, slow.lock(slow.records().get(9)));
		}
	}

	private static void sharesReaderAndWriter(Path file) throws Exception {
		ExecutorService pool = Executors.newFixedThreadPool(4);
		try (CSVWriter writer = new CSVWriter(file, List.of("a", "b"))) {
			List<Future<?>> parts = new ArrayList<>();
			for (int part = 0; part < 4; part++) {
				int from = part * 3_000;
				parts.add(pool.submit(() -> {
					for (int i = from; i < from + 3_000; i++) writer.writeRow(i, "x" + i);
					return null;
				}));
			}
			for (Future<?> part : parts) part.get();
		}
		Set<String> seen = ConcurrentHashMap.newKeySet();
		AtomicInteger read = new AtomicInteger();
		try (CSVReader reader = new CSVReader(file)) {
			List<Future<?>> parts = new ArrayList<>();
			for (int part = 0; part < 4; part++) {
				parts.add(pool.submit(() -> {
					CSVRecord record;
					while ((record = reader.readRecord()) != null) {
						read.incrementAndGet();
						if (record.text("b").equals("x" + record.text("a"))) seen.add(record.text("a"));
					}
					return null;
				}));
			}
			for (Future<?> part : parts) part.get();
		}
		pool.shutdown();
		Check.equal("4 threads read with one reader", 12_000, read.get());
		Check.equal("every row was written whole, once", 12_000, seen.size());
	}

	private static void locksManyRecords(Path file) throws Exception {
		int count = 5_000;
		try (CSVWriter writer = new CSVWriter(file, List.of("id", "v"))) {
			for (int i = 0; i < count; i++) writer.writeRow(i, 0);
		}
		try (CSVTable table = CSVTable.loadShared(file)) {
			CSVRecord record;
			while ((record = table.next()) != null) table.set(record, "v", 1);
		}
		Check.equal("5,000 records locked at once", (long) count,
				CSVReader.readAll(file).stream().filter(r -> r.value("v").equals(1L)).count());
	}
}
