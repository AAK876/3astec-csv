// Copyright 2026 Amr A. AlKhuffash
// SPDX-License-Identifier: Apache-2.0

package com._3astec.data.csv;

import com._3astec.data.csv.CSVReader.CSVRecord;
import com._3astec.data.csv.CSVReader.DateFormats;
import com._3astec.data.csv.CSVReader.Field;
import com._3astec.data.csv.CSVReader.FileLocks;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A CSV file whose first row names the columns. Rows are read by column name, so the
 * columns may be in any order and extra columns are ignored.
 *
 * There are two ways to use it:
 *   - load() keeps the whole table in memory, with typed values, and hands out its records one
 *     at a time with next() or several at a time with nextBatch(). Changes made with add(),
 *     set() and remove() go back to the file with save(), or by themselves with close().
 *   - read() and write() move a whole file in one call, with every value as text
 *
 *   try (CSVTable table = CSVTable.load(Path.of("patients.csv"))) {
 *       CSVRecord record;
 *       while ((record = table.next()) != null) {
 *           if (record.value("phone") == null) table.set(record, "phone", "unknown");
 *       }
 *   } // close() is called here and writes the changes to patients.csv
 *
 * Java has no destructors, so a table that is neither saved nor closed loses its changes.
 * close() also runs when the try block ends with an exception, and then saves the changes made
 * up to that point. To save only when everything succeeded, leave out the try and call save().
 *
 * When the file does not write dates as 2026-12-10, give load() its date format, for example
 * CSVTable.load(file, "MM/dd/yyyy HH:mm:ss"). add() and set() then write dates that way too.
 *
 * Several threads can use one table; processAll() starts and manages them for you.
 *
 * Loading and saving wait until nobody else is reading or writing the file. In between the file
 * is free, so save() replaces what others have written since load(). Use loadShared() to keep it.
 *
 * Several processes can change one file at the same time when all of them use loadShared().
 * Each locks only the records it works on, and save() puts its own changes into the file as it
 * is then, so the changes of the others are kept:
 *
 *   try (CSVTable table = CSVTable.loadShared(file)) {
 *       table.processAll(4, record -> {
 *           if (record.text("status").equals("new")) table.set(record, "status", "done");
 *       });
 *   }
 */
public final class CSVTable implements AutoCloseable {

	private final Path file;
	private final char delimiter;
	private final DateFormats dateFormats;
	private final List<String> columns;
	private final List<CSVRecord> records; // always in order of lineNumber, which is unique
	private int position = 0; // index of the next record to hand out
	private int nextLineNumber; // for the next added record; never reused
	private boolean changed = false; // there are changes that are not in the file yet

	// Only used by loadShared(). Records are known by their line number.
	private final FileLocks lockFile; // null when the table is not shared
	private final Map<Integer, List<String>> originals = new TreeMap<>(); // changed or removed: the text in the file
	private final TreeSet<Integer> added = new TreeSet<>(); // not in the file yet
	private final TreeSet<Integer> busy = new TreeSet<>(); // passed over by next(), as another process had them
	private final Map<Integer, Long> locked = new HashMap<>(); // the lock byte of each record locked here
	private final Map<Long, Integer> locksPerByte = new HashMap<>(); // more than 1 when records have the same text
	private Map<Long, Integer> inFile = null; // records in the file per lock byte; null: the same as were loaded
	private long version; // of the file that inFile describes
	private boolean closed = false;

	private CSVTable(Path file, char delimiter, DateFormats dateFormats, List<String> columns,
			List<CSVRecord> records, FileLocks lockFile, long version) {
		this.lockFile = lockFile;
		this.version = version;
		this.file = file;
		this.delimiter = delimiter;
		this.dateFormats = dateFormats;
		this.columns = columns;
		this.records = records;
		this.nextLineNumber = records.isEmpty() ? 2 : records.get(records.size() - 1).lineNumber() + 1;
	}

	/** Loads a whole comma-separated file. Date formats are optional; the first one that fits a value is used. */
	public static CSVTable load(Path file, String... dateFormats) throws IOException {
		return load(file, ',', dateFormats);
	}

	public static CSVTable load(Path file, char delimiter, String... dateFormats) throws IOException {
		return read(file, delimiter, dateFormats, null, 0);
	}

	/**
	 * Loads a file that other processes may change at the same time. They must all use this method.
	 * Always close a shared table: that frees its locks.
	 */
	public static CSVTable loadShared(Path file, String... dateFormats) throws IOException {
		return loadShared(file, ',', dateFormats);
	}

	public static CSVTable loadShared(Path file, char delimiter, String... dateFormats) throws IOException {
		Path realFile = file.toRealPath(); // so that every process and table uses the same lock file
		FileLocks lockFile = FileLocks.open(realFile);
		try (FileLocks.Hold hold = lockFile.reserve(false)) {
			return read(realFile, delimiter, dateFormats, lockFile, lockFile.version());
		} catch (IOException | RuntimeException e) {
			lockFile.close();
			throw e;
		}
	}

	private static CSVTable read(Path file, char delimiter, String[] dateFormats, FileLocks lockFile, long version)
			throws IOException {
		List<CSVRecord> records = new ArrayList<>();
		try (CSVReader reader = lockFile == null
				? new CSVReader(file, delimiter, dateFormats)
				: new CSVReader(file, delimiter, new DateFormats(dateFormats), null)) { // reserved by loadShared()
			CSVRecord record;
			while ((record = reader.readRecord()) != null) records.add(record);
			return new CSVTable(file, delimiter, reader.dateFormats(), reader.columns(), records, lockFile, version);
		}
	}

	public List<String> columns() {
		return columns;
	}

	/** A copy of the list of records, handed out or not. Does not affect next() and nextBatch(). */
	public synchronized List<CSVRecord> records() {
		return List.copyOf(records);
	}

	// The methods are synchronized: several threads can take and change records of one table,
	// and no record is handed out twice.

	// A shared table locks every record that it hands out. It leaves out records that another
	// process has changed or removed since the table was loaded. Records that another process has
	// locked are kept for last; when only those are left, next() returns null and remaining() is
	// not 0. Calling next() again later tries them again.

	/** Hands out the next record, or null when none are left. */
	public synchronized CSVRecord next() {
		if (lockFile == null) return position < records.size() ? records.get(position++) : null;
		List<CSVRecord> batch = nextBatch(1);
		return batch.isEmpty() ? null : batch.get(0);
	}

	/** Hands out up to size records. The last batch may be smaller; an empty list means none are left. */
	public synchronized List<CSVRecord> nextBatch(int size) {
		if (size < 1) throw new IllegalArgumentException("Batch size must be at least 1, not " + size);
		if (lockFile != null) return nextShared(size);
		int from = position;
		position += Math.min(size, records.size() - from);
		return List.copyOf(records.subList(from, position));
	}

	/** How many records have not been handed out yet. */
	public synchronized int remaining() {
		return records.size() - position + busy.size();
	}

	/** Starts again from the first record. */
	public synchronized void reset() {
		position = 0;
		busy.clear();
	}

	/** The work that processAll() does for each record. */
	@FunctionalInterface
	public interface RecordAction {
		void run(CSVRecord record) throws Exception;
	}

	/**
	 * Hands out all remaining records to the given number of threads, runs the action for each
	 * record, and waits until all are done. The action may call the methods of this table.
	 * When an action fails, no more records are handed out, the other threads finish the record
	 * they are on, and the first error is thrown here.
	 *
	 * @return how many records were processed
	 */
	public int processAll(int threads, RecordAction action) throws IOException, InterruptedException {
		if (threads < 1) throw new IllegalArgumentException("At least 1 thread is needed, not " + threads);
		AtomicInteger processed = new AtomicInteger();
		AtomicReference<Throwable> failure = new AtomicReference<>();
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		for (int i = 0; i < threads; i++) {
			pool.execute(() -> {
				try {
					CSVRecord record;
					while (failure.get() == null && (record = next()) != null) {
						action.run(record);
						processed.incrementAndGet();
					}
				} catch (Throwable e) {
					failure.compareAndSet(null, e);
				}
			});
		}
		pool.shutdown();
		try {
			pool.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS);
		} catch (InterruptedException e) {
			failure.compareAndSet(null, e);
			pool.shutdownNow();
			pool.awaitTermination(10, TimeUnit.SECONDS);
			throw e;
		}

		Throwable error = failure.get();
		if (error instanceof IOException e) throw e;
		if (error instanceof RuntimeException e) throw e;
		if (error instanceof Error e) throw e;
		if (error != null) throw new IllegalStateException("Processing a record failed: " + error.getMessage(), error);
		return processed.get();
	}

	// ---- Changing the table ----

	// In a shared table, set() and remove() lock the record if it is not locked yet. They throw an
	// IllegalStateException when another process has it, or has changed it. Use lock() to ask first.

	/** Adds a record at the end. Give one value per column, in column order; null means empty. */
	public synchronized CSVRecord add(Object... values) {
		if (values.length != columns.size()) {
			throw new IllegalArgumentException("Got " + values.length + " values for " + columns.size() + " columns");
		}
		List<Field> fields = new ArrayList<>(values.length);
		for (int i = 0; i < values.length; i++) fields.add(toField(columns.get(i), values[i]));
		if (lockFile != null) {
			checkOpen();
			added.add(nextLineNumber);
		}
		CSVRecord record = new CSVRecord(nextLineNumber++, List.copyOf(fields));
		records.add(record);
		changed = true;
		return record;
	}

	/**
	 * Changes one value of a record of this table; null makes it empty. Records themselves never
	 * change, so this returns the new version. The record passed in may be an older version:
	 * changes made to it earlier are kept.
	 */
	public synchronized CSVRecord set(CSVRecord record, String column, Object value) {
		int col = columns.indexOf(column);
		if (col < 0) throw new IllegalArgumentException("There is no column named '" + column + "'");
		int index = indexOf(record);
		if (lockFile != null) lockForChange(records.get(index));
		List<Field> fields = new ArrayList<>(records.get(index).fields());
		fields.set(col, toField(column, value));
		CSVRecord updated = new CSVRecord(record.lineNumber(), List.copyOf(fields));
		records.set(index, updated);
		changed = true;
		return updated;
	}

	/** Makes a field from a new value. Dates get the format of the file, if one was given to load(). */
	private Field toField(String column, Object value) {
		String text = dateFormats.format(value);
		return Field.of(column, text != null ? text : CSVWriter.format(value), dateFormats);
	}

	/** Removes a record of this table. */
	public synchronized void remove(CSVRecord record) {
		int index = indexOf(record);
		if (lockFile != null) {
			lockForChange(records.get(index));
			added.remove(record.lineNumber());
			busy.remove(record.lineNumber());
		}
		records.remove(index);
		if (index < position) position--; // so that next() does not skip a record
		changed = true;
	}

	/** Finds the current version of a record. */
	private int indexOf(CSVRecord record) {
		int index = find(record.lineNumber());
		if (index < 0) throw new IllegalArgumentException("Record " + record.lineNumber() + " is not in the table");
		return index;
	}

	/** The index of the record with this line number (binary search), or -1. */
	private int find(int lineNumber) {
		int low = 0;
		int high = records.size() - 1;
		while (low <= high) {
			int middle = (low + high) >>> 1;
			int difference = Integer.compare(records.get(middle).lineNumber(), lineNumber);
			if (difference == 0) return middle;
			if (difference < 0) low = middle + 1;
			else high = middle - 1;
		}
		return -1;
	}

	// ---- Sharing the file with other processes ----

	private enum LockResult { LOCKED, BUSY, CHANGED }

	/**
	 * Locks one record of a shared table, so that no other process can lock or change it. The rest
	 * of the file stays free. Does not wait.
	 *
	 * @return false when another process has locked it, or has changed or removed it since this
	 *         table was loaded (then load the table again to see the new version)
	 */
	public synchronized boolean lock(CSVRecord record) throws IOException {
		checkShared();
		checkOpen();
		return tryLock(records.get(indexOf(record))) == LockResult.LOCKED;
	}

	/**
	 * Frees a record that was locked by lock(), next() or nextBatch(). A record with changes stays
	 * locked until they are saved: save() frees the records that it writes, close() frees all.
	 */
	public synchronized void unlock(CSVRecord record) throws IOException {
		checkShared();
		checkOpen();
		if (!originals.containsKey(record.lineNumber())) free(record.lineNumber());
	}

	private void checkShared() {
		if (lockFile == null) throw new IllegalStateException("Load the table with loadShared() to lock records");
	}

	private void checkOpen() {
		if (closed) throw new IllegalStateException("The table of " + file.getFileName() + " is closed");
	}

	private List<CSVRecord> nextShared(int size) {
		checkOpen();
		List<CSVRecord> batch = new ArrayList<>();
		try {
			List<Integer> passedOver = List.copyOf(busy);
			while (batch.size() < size && position < records.size()) {
				CSVRecord record = records.get(position);
				LockResult result = tryLock(record);
				position++;
				if (result == LockResult.LOCKED) batch.add(record);
				else if (result == LockResult.BUSY) busy.add(record.lineNumber());
			}
			for (int lineNumber : passedOver) {
				if (batch.size() == size) break;
				CSVRecord record = records.get(find(lineNumber));
				LockResult result = tryLock(record);
				if (result != LockResult.BUSY) busy.remove(lineNumber);
				if (result == LockResult.LOCKED) batch.add(record);
			}
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		return List.copyOf(batch);
	}

	/** The record must be the current version in this table. */
	private LockResult tryLock(CSVRecord record) throws IOException {
		int lineNumber = record.lineNumber();
		if (locked.containsKey(lineNumber) || added.contains(lineNumber)) return LockResult.LOCKED;

		long recordByte = FileLocks.byteOf(texts(record));
		int mine = locksPerByte.getOrDefault(recordByte, 0);
		if (mine == 0 && !lockFile.lockRecord(recordByte)) return LockResult.BUSY;

		boolean unchanged = false;
		try {
			// Look at the file only now: once the record is locked, nobody else can change it.
			unchanged = countInFile(recordByte, mine + 1) > mine;
		} finally {
			if (!unchanged && mine == 0) lockFile.unlockRecord(recordByte);
		}
		if (!unchanged) return LockResult.CHANGED;

		locked.put(lineNumber, recordByte);
		locksPerByte.put(recordByte, mine + 1);
		return LockResult.LOCKED;
	}

	/** How many records in the file have this lock byte. Reads the file again only if it was saved since. */
	private int countInFile(long recordByte, int whenAsLoaded) throws IOException {
		if (lockFile.version() != version) {
			try (FileLocks.Hold hold = lockFile.reserve(false)) {
				long newVersion = lockFile.version();
				List<List<String>> rows = new ArrayList<>();
				for (CSVRecord record : readFile()) rows.add(texts(record));
				inFile = countPerByte(rows);
				version = newVersion;
			}
		}
		return inFile == null ? whenAsLoaded : inFile.getOrDefault(recordByte, 0);
	}

	private void lockForChange(CSVRecord record) {
		checkOpen();
		LockResult result;
		try {
			result = tryLock(record);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		if (result == LockResult.BUSY) {
			throw new IllegalStateException("Record " + record.lineNumber() + " is locked by another process");
		}
		if (result == LockResult.CHANGED) {
			throw new IllegalStateException("Record " + record.lineNumber()
					+ " was changed or removed by another process; load the table again");
		}
		if (!added.contains(record.lineNumber())) originals.putIfAbsent(record.lineNumber(), texts(record));
	}

	private void free(int lineNumber) throws IOException {
		Long recordByte = locked.remove(lineNumber);
		if (recordByte == null) return;
		int left = locksPerByte.merge(recordByte, -1, Integer::sum);
		if (left > 0) return;
		locksPerByte.remove(recordByte);
		lockFile.unlockRecord(recordByte);
	}

	/** Puts the changes of this table into the file as it is now, which others may have changed. */
	private void saveShared() throws IOException {
		checkOpen();
		if (!changed) return;
		try (FileLocks.Hold hold = lockFile.reserve(true)) {
			List<CSVRecord> current = readFile();
			List<List<String>> rows = new ArrayList<>(current.size() + added.size());
			Map<List<String>, List<Integer>> places = new HashMap<>(); // where the records changed here are now
			for (List<String> original : originals.values()) places.put(original, new ArrayList<>());
			for (CSVRecord record : current) {
				List<String> texts = texts(record);
				List<Integer> found = places.get(texts);
				if (found != null) found.add(rows.size());
				rows.add(texts);
			}

			for (Map.Entry<Integer, List<String>> entry : originals.entrySet()) {
				int lineNumber = entry.getKey();
				List<Integer> found = places.get(entry.getValue());
				if (found.isEmpty()) {
					throw new IOException("Could not save " + file.getFileName() + ": record " + lineNumber
							+ " was changed by a program that does not use loadShared()");
				}
				// Of records with the same text, take the one closest to where this one was.
				Integer closest = found.get(0);
				for (Integer place : found) {
					if (Math.abs(current.get(place).lineNumber() - lineNumber)
							< Math.abs(current.get(closest).lineNumber() - lineNumber)) closest = place;
				}
				found.remove(closest);
				int index = find(lineNumber);
				rows.set(closest, index < 0 ? null : texts(records.get(index)));
			}
			rows.removeIf(row -> row == null);
			for (int lineNumber : added) rows.add(texts(records.get(find(lineNumber))));

			replace(file, writeTemp(rows));
			inFile = countPerByte(rows);
			version = lockFile.version();
		}
		changed = false;
		added.clear();
		List<Integer> written = List.copyOf(originals.keySet());
		originals.clear();
		for (int lineNumber : written) free(lineNumber);
	}

	/** Reads the file as it is now. Only call this while it is reserved. */
	private List<CSVRecord> readFile() throws IOException {
		List<CSVRecord> current = new ArrayList<>();
		try (CSVReader reader = new CSVReader(file, delimiter, new DateFormats(), null)) {
			if (!reader.columns().equals(columns)) {
				throw new IOException("The columns of " + file.getFileName() + " were changed by another program");
			}
			CSVRecord record;
			while ((record = reader.readRecord()) != null) current.add(record);
		}
		return current;
	}

	private static Map<Long, Integer> countPerByte(List<List<String>> rows) {
		Map<Long, Integer> counts = new HashMap<>();
		for (List<String> row : rows) counts.merge(FileLocks.byteOf(row), 1, Integer::sum);
		return counts;
	}

	private static List<String> texts(CSVRecord record) {
		return record.fields().stream().map(Field::text).toList();
	}

	// ---- Writing the table back ----

	/**
	 * Writes the whole table back to the file it was loaded from, replacing its contents. If this
	 * fails, the old file is left as it was and the changes stay in memory, so it can be retried.
	 *
	 * A shared table only writes its own changes and keeps those of other processes. It does not
	 * show the changes of others afterwards; load the table again for that.
	 */
	public synchronized void save() throws IOException {
		if (lockFile != null) {
			saveShared();
			return;
		}
		List<List<String>> rows = new ArrayList<>(records.size());
		for (CSVRecord record : records) rows.add(texts(record));
		try (FileLocks.Hold hold = FileLocks.reserve(file, true)) {
			replace(file, writeTemp(rows));
		}
		changed = false;
	}

	/** Writes the temporary file. Only call this while the real file is reserved. */
	private Path writeTemp(List<List<String>> rows) throws IOException {
		Path temp = file.resolveSibling(file.getFileName() + ".tmp");
		try (CSVWriter writer = new CSVWriter(temp, columns, delimiter, null)) {
			// By position rather than by name, in case two columns have the same name.
			for (List<String> row : rows) writer.writeRow(row.toArray());
		} catch (IOException e) {
			Files.deleteIfExists(temp);
			throw new IOException("Could not save " + file.getFileName() + ": " + e.getMessage(), e);
		}
		return temp;
	}

	/**
	 * Saves the table if it has changes that are not saved yet. A shared table also frees its
	 * locks, even if saving fails, and cannot be used afterwards. To be able to try again, call
	 * save() before close().
	 */
	@Override
	public synchronized void close() throws IOException {
		if (closed) return;
		try {
			if (changed) save();
		} finally {
			if (lockFile != null) {
				closed = true;
				for (long recordByte : locksPerByte.keySet()) lockFile.unlockRecord(recordByte);
				lockFile.close();
			}
		}
	}

	// ---- Whole files as text ----

	/** One data row. number() is its position in the file (header = 1), for error messages. */
	public record Row(Path file, int number, Map<String, String> values) {

		/** The value, trimmed; empty string when blank. */
		public String get(String column) {
			String v = values.get(column);
			return v == null ? "" : v.trim();
		}

		/** The value, or an error naming the file and row when it is blank. */
		public String required(String column) {
			String v = get(column);
			if (v.isEmpty()) throw error("'" + column + "' is empty");
			return v;
		}

		public IllegalStateException error(String message) {
			return new IllegalStateException(file.getFileName() + " row " + number + ": " + message);
		}
	}

	/** Reads a file, checking that the header has every required column. */
	public static List<Row> read(Path file, List<String> requiredColumns) throws IOException {
		List<List<String>> lines;
		try (FileLocks.Hold hold = FileLocks.reserve(file, false);
				BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
			lines = CSV.parse(reader);
		} catch (IOException e) {
			throw new IOException(file.getFileName() + ": " + e.getMessage(), e);
		}
		if (lines.isEmpty()) throw new IOException(file.getFileName() + " is empty; it needs a header row");

		List<String> header = lines.get(0).stream().map(String::trim).toList();
		for (String column : requiredColumns) {
			if (!header.contains(column)) {
				throw new IOException(file.getFileName() + " is missing the column '" + column + "'. Header is: " + header);
			}
		}

		List<Row> rows = new ArrayList<>();
		for (int i = 1; i < lines.size(); i++) {
			List<String> fields = lines.get(i);
			if (fields.stream().allMatch(String::isBlank)) continue; // skip blank lines
			Map<String, String> values = new HashMap<>();
			for (int col = 0; col < header.size() && col < fields.size(); col++) {
				values.put(header.get(col), fields.get(col));
			}
			rows.add(new Row(file, i + 1, values));
		}
		return rows;
	}

	/**
	 * Writes the header and rows. The data goes to a temporary file first, which then replaces
	 * the real one, so a crash mid-write never leaves a half-written file. A UTF-8 byte order
	 * mark is added so Excel shows Arabic text correctly.
	 */
	public static void write(Path file, List<String> header, List<List<String>> rows) throws IOException {
		try (FileLocks.Hold hold = FileLocks.reserve(file, true)) {
			writeReserved(file, header, rows);
		}
	}

	private static void writeReserved(Path file, List<String> header, List<List<String>> rows) throws IOException {
		Path temp = file.resolveSibling(file.getFileName() + ".tmp");
		try (BufferedWriter writer = Files.newBufferedWriter(temp, StandardCharsets.UTF_8)) {
			writer.write('﻿');
			List<List<String>> all = new ArrayList<>(rows.size() + 1);
			all.add(header);
			all.addAll(rows);
			CSV.write(writer, all);
		}
		replace(file, temp);
	}

	/** Puts the finished temporary file in place of the real one. */
	private static void replace(Path file, Path temp) throws IOException {
		try {
			Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (AtomicMoveNotSupportedException e) {
			Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
		} catch (IOException e) {
			Files.deleteIfExists(temp);
			// The message is safe to show users; the cause (with full paths) goes to the server log.
			throw new IOException("Could not save " + file.getFileName()
					+ ". Is it open in Excel or another program? Close it and try again.", e);
		}
	}
}
