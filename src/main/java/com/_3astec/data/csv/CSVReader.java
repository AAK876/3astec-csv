// Copyright 2026 Amr A. AlKhuffash
// SPDX-License-Identifier: Apache-2.0

package com._3astec.data.csv;

import java.io.BufferedReader;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.math.BigDecimal;
import java.nio.channels.FileLock;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.text.ParsePosition;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.ResolverStyle;
import java.time.temporal.ChronoField;
import java.time.temporal.Temporal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Reads a CSV file one record at a time and works out the type of every field.
 * Uses only the Java standard library. Each record goes through four steps:
 *   1. readLogicalLine - read a line into a string
 *   2. split           - cut the string at the delimiter into an array of strings
 *   3. detectType      - look at the characters of each string to decide its type
 *   4. readRecord      - convert the values and put them all into one CSVRecord
 *
 * The first line of the file must hold the column names. The file must be UTF-8.
 *
 *   try (CSVReader reader = new CSVReader(Path.of("patients.csv"))) {
 *       CSVRecord record;
 *       while ((record = reader.readRecord()) != null) {
 *           System.out.println(record.text("first_name") + " " + record.value("dob"));
 *       }
 *   }
 *
 * Dates such as 2026-12-10 are always recognised. For a file that writes them in another way,
 * give the format, or several: new CSVReader(file, "dd/MM/yyyy HH:mm:ss", "dd/MM/yyyy").
 * The letters are those of java.time.format.DateTimeFormatter, and DD/MM/YYYY works as well.
 *
 * Only one CSVReader or CSVWriter at a time can use a file. While this reader is open, others wait
 * for their turn, in other threads and in other programs that use these classes. The file is free
 * again after the last record or after close(), so always close the reader.
 */
public final class CSVReader implements AutoCloseable {

	/** The type of a field, with the Java class that its value has. */
	public enum FieldType {
		EMPTY,     // null
		INTEGER,   // Long
		DECIMAL,   // BigDecimal
		BOOLEAN,   // Boolean
		DATE,      // LocalDate,     2026-12-10
		TIME,      // LocalTime,     09:00 or 09:00:30
		DATE_TIME, // LocalDateTime, 2026-12-10T09:00:30 (a space instead of T also works)
		TEXT       // String
	}

	/** One field: its column name, detected type, converted value, and the text as it was in the file. */
	public record Field(String name, FieldType type, Object value, String text) {

		/** Makes a field from its text, detecting the type. The given date formats are tried first. */
		static Field of(String name, String text, DateFormats dateFormats) {
			Temporal date = dateFormats.parse(text.trim());
			if (date != null) return new Field(name, DateFormats.typeOf(date), date, text);

			FieldType type = detectType(text);
			return new Field(name, type, convert(text, type), text);
		}
	}

	/**
	 * One record of the file. lineNumber is the line it starts on (the header is normally line 1).
	 * A record added to a CSVTable gets the next unused number instead.
	 */
	public record CSVRecord(int lineNumber, List<Field> fields) {

		public Field field(String name) {
			for (Field field : fields) {
				if (field.name().equals(name)) return field;
			}
			throw new IllegalArgumentException("There is no column named '" + name + "'");
		}

		/** The converted value (Long, LocalDate, ...); null when the field is empty. */
		public Object value(String name) {
			return field(name).value();
		}

		/** The text as it was in the file, whatever type was detected. */
		public String text(String name) {
			return field(name).text();
		}
	}

	// Always fits in a long, which holds every 18-digit number.
	private static final int MAX_INTEGER_DIGITS = 18;

	private final String fileName;
	private final char delimiter;
	private final DateFormats dateFormats;
	private final BufferedReader in;
	private final String[] header;
	private FileLocks.Hold hold; // keeps the file reserved for this reader; null when it is not
	private boolean finished = false;
	private int linesRead = 0;
	private int recordStart = 0; // line on which the current record starts

	/** Opens a comma-separated file. Date formats are optional; the first one that fits a value is used. */
	public CSVReader(Path file, String... dateFormats) throws IOException {
		this(file, ',', dateFormats);
	}

	/** Waits until nobody else is reading or writing the file, and then opens it. */
	public CSVReader(Path file, char delimiter, String... dateFormats) throws IOException {
		this(file, checkDelimiter(delimiter), new DateFormats(dateFormats), FileLocks.reserve(file, false));
	}

	/** For a file that is reserved already. The reader frees the hold when it is done; it can be null. */
	CSVReader(Path file, char delimiter, DateFormats dateFormats, FileLocks.Hold hold) throws IOException {
		this.fileName = file.getFileName().toString();
		this.delimiter = delimiter;
		this.dateFormats = dateFormats;
		this.hold = hold;
		try {
			this.in = Files.newBufferedReader(file, StandardCharsets.UTF_8);
		} catch (IOException | RuntimeException e) {
			free();
			throw e;
		}
		try {
			String line = readLogicalLine();
			if (line == null) throw new IOException(fileName + " is empty; it needs a header row");
			this.header = split(line);
			for (int i = 0; i < header.length; i++) header[i] = header[i].trim();
		} catch (IOException | RuntimeException e) {
			close();
			throw e;
		}
	}

	static char checkDelimiter(char delimiter) {
		if (delimiter == '"' || delimiter == '\n' || delimiter == '\r') {
			throw new IllegalArgumentException("A quote or line break cannot be the delimiter");
		}
		return delimiter;
	}

	/** Reads a whole comma-separated file. */
	public static List<CSVRecord> readAll(Path file, String... dateFormats) throws IOException {
		List<CSVRecord> records = new ArrayList<>();
		try (CSVReader reader = new CSVReader(file, dateFormats)) {
			CSVRecord record;
			while ((record = reader.readRecord()) != null) records.add(record);
		}
		return records;
	}

	/** The column names, in file order. */
	public List<String> columns() {
		return List.of(header);
	}

	DateFormats dateFormats() {
		return dateFormats;
	}

	/** Returns the next record, or null at the end of the file. Threads can share one reader. */
	public synchronized CSVRecord readRecord() throws IOException {
		if (finished) return null;
		String line = readLogicalLine();
		if (line == null) {
			finished = true;
			close(); // let others use the file as soon as possible
			return null;
		}

		String[] values = split(line);
		if (values.length != header.length) {
			throw error("has " + values.length + " fields but the header has " + header.length);
		}

		List<Field> fields = new ArrayList<>(values.length);
		for (int i = 0; i < values.length; i++) fields.add(Field.of(header[i], values[i], dateFormats));
		return new CSVRecord(recordStart, List.copyOf(fields));
	}

	@Override
	public synchronized void close() throws IOException {
		try {
			in.close();
		} finally {
			free();
		}
	}

	private void free() throws IOException {
		FileLocks.Hold held = hold;
		hold = null;
		if (held != null) held.close();
	}

	// ---- Step 1: read a line into a string ----

	/**
	 * Reads the next line that is not blank. When a quoted field contains line breaks, the
	 * lines it covers are joined with \n so that the whole record is in one string.
	 */
	private String readLogicalLine() throws IOException {
		String line;
		do {
			line = readLine();
			if (line == null) return null;
		} while (line.isBlank());

		recordStart = linesRead;
		boolean open = endsInsideQuotes(line, false);
		if (!open) return line;

		StringBuilder joined = new StringBuilder(line);
		while (open) {
			line = readLine();
			if (line == null) throw error("a quoted field is never closed");
			joined.append('\n').append(line);
			open = endsInsideQuotes(line, true);
		}
		return joined.toString();
	}

	private String readLine() throws IOException {
		String line;
		try {
			line = in.readLine();
		} catch (CharacterCodingException e) {
			throw new IOException(fileName + " is not UTF-8 text. In Excel, save it as \"CSV UTF-8\".", e);
		}
		if (line == null) return null;
		linesRead++;
		// Excel puts an invisible byte order mark at the start of UTF-8 files.
		if (linesRead == 1 && !line.isEmpty() && line.charAt(0) == '\uFEFF') line = line.substring(1);
		return line;
	}

	/** Tells whether a quoted field is still open at the end of the line. */
	private boolean endsInsideQuotes(String line, boolean inQuotes) {
		boolean canOpen = !inQuotes; // true at the start of a field and just after a closing quote ("")
		for (int i = 0; i < line.length(); i++) {
			char c = line.charAt(i);
			if (inQuotes) {
				if (c == '"') {
					inQuotes = false;
					canOpen = true;
				}
			} else if (c == '"' && canOpen) {
				inQuotes = true;
			} else {
				canOpen = c == delimiter;
			}
		}
		return inQuotes;
	}

	// ---- Step 2: split the string at the delimiter ----

	/**
	 * Splits a line into its fields. A delimiter inside double quotes belongs to the field, the
	 * surrounding quotes are removed, and a doubled quote ("") inside them becomes one quote.
	 */
	private String[] split(String line) throws IOException {
		List<String> fields = new ArrayList<>();
		StringBuilder field = new StringBuilder();
		boolean inQuotes = false;
		boolean closed = false; // the quoted field has ended; only a delimiter may follow

		for (int i = 0; i < line.length(); i++) {
			char c = line.charAt(i);
			if (inQuotes) {
				if (c != '"') {
					field.append(c);
				} else if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
					field.append('"');
					i++; // skip the second quote of the pair
				} else {
					inQuotes = false;
					closed = true;
				}
			} else if (c == delimiter) {
				fields.add(field.toString());
				field.setLength(0);
				closed = false;
			} else if (closed) {
				throw error("unexpected '" + c + "' after the closing quote of field " + (fields.size() + 1));
			} else if (c == '"') {
				if (field.length() > 0) {
					throw error("field " + (fields.size() + 1)
							+ " has a quote in the middle; put the whole field in quotes and write \"\" for each quote");
				}
				inQuotes = true;
			} else {
				field.append(c);
			}
		}
		fields.add(field.toString());
		return fields.toArray(new String[0]);
	}

	// ---- Step 3: detect the type by checking characters ----

	/** Decides the type of a field, without any extra date formats. Spaces around the value are ignored. */
	public static FieldType detectType(String text) {
		String s = text.trim();
		if (s.isEmpty()) return FieldType.EMPTY;

		char first = s.charAt(0);
		if (isDigit(first) || first == '-') {
			if (isDate(s)) return FieldType.DATE;
			if (isTime(s)) return FieldType.TIME;
			if (isDateTime(s)) return FieldType.DATE_TIME;
			return detectNumber(s);
		}
		if (s.equalsIgnoreCase("true") || s.equalsIgnoreCase("false")) return FieldType.BOOLEAN;
		return FieldType.TEXT;
	}

	/**
	 * INTEGER for -12, DECIMAL for 12.50, otherwise TEXT. A number with an extra leading zero,
	 * such as the phone number 0123456789, is TEXT because the zero would be lost.
	 */
	private static FieldType detectNumber(String s) {
		int start = s.charAt(0) == '-' ? 1 : 0;
		int point = -1;
		for (int i = start; i < s.length(); i++) {
			char c = s.charAt(i);
			if (c == '.' && point < 0) {
				point = i;
			} else if (!isDigit(c)) {
				return FieldType.TEXT;
			}
		}

		int wholeDigits = (point < 0 ? s.length() : point) - start;
		if (wholeDigits == 0) return FieldType.TEXT;                              // "-" or "-.5"
		if (wholeDigits > 1 && s.charAt(start) == '0') return FieldType.TEXT;     // "0123456789"
		if (point < 0) return wholeDigits <= MAX_INTEGER_DIGITS ? FieldType.INTEGER : FieldType.TEXT;
		return point < s.length() - 1 ? FieldType.DECIMAL : FieldType.TEXT;       // "5." is text
	}

	/** yyyy-MM-dd, and a day that exists: 2026-02-30 is not a date. */
	private static boolean isDate(String s) {
		if (!matches(s, "dddd-dd-dd")) return false;
		int year = number(s, 0, 4);
		int month = number(s, 5, 7);
		int day = number(s, 8, 10);
		return month >= 1 && month <= 12 && day >= 1 && day <= YearMonth.of(year, month).lengthOfMonth();
	}

	/** HH:mm or HH:mm:ss, on the 24-hour clock. */
	private static boolean isTime(String s) {
		if (!matches(s, "dd:dd") && !matches(s, "dd:dd:dd")) return false;
		return number(s, 0, 2) <= 23 && number(s, 3, 5) <= 59 && (s.length() == 5 || number(s, 6, 8) <= 59);
	}

	private static boolean isDateTime(String s) {
		return s.length() > 11 && (s.charAt(10) == 'T' || s.charAt(10) == ' ')
				&& isDate(s.substring(0, 10)) && isTime(s.substring(11));
	}

	/** Compares character by character: 'd' in the pattern is any digit, anything else is itself. */
	private static boolean matches(String s, String pattern) {
		if (s.length() != pattern.length()) return false;
		for (int i = 0; i < s.length(); i++) {
			char expected = pattern.charAt(i);
			char c = s.charAt(i);
			if (expected == 'd' ? !isDigit(c) : c != expected) return false;
		}
		return true;
	}

	/** 0-9 only. Character.isDigit would also accept digits of other scripts, such as Arabic ones. */
	private static boolean isDigit(char c) {
		return c >= '0' && c <= '9';
	}

	private static int number(String s, int from, int to) {
		return Integer.parseInt(s.substring(from, to));
	}

	// ---- Step 4: convert the string to its type ----

	private static Object convert(String text, FieldType type) {
		String s = text.trim();
		return switch (type) {
			case EMPTY -> null;
			case INTEGER -> Long.valueOf(s);
			case DECIMAL -> new BigDecimal(s);
			case BOOLEAN -> s.equalsIgnoreCase("true");
			case DATE -> LocalDate.parse(s);
			case TIME -> LocalTime.parse(s);
			case DATE_TIME -> LocalDateTime.of(LocalDate.parse(s.substring(0, 10)), LocalTime.parse(s.substring(11)));
			case TEXT -> text;
		};
	}

	private IOException error(String message) {
		return new IOException(fileName + " line " + recordStart + ": " + message);
	}

	// ---- One at a time: waiting for others who use the file ----

	/**
	 * Lets only one reader or writer use a CSV file at a time. CSVReader, CSVWriter and CSVTable
	 * all go through this.
	 *
	 * The locks are on parts of a small companion file (patients.csv.lock), not on the CSV file
	 * itself: saving a table replaces the CSV file, and its records move when others change. In it
	 *   - bytes 0 to 7 hold a version number that goes up with every write
	 *   - byte 8 is locked while somebody reads or writes the CSV file
	 *   - every record has a byte of its own further on, found from its text, which CSVTable locks
	 *     while it works on a record of a shared table. The file does not really grow to that size.
	 *
	 * The operating system frees the locks of a process that ends, even if it crashes. The
	 * companion file must not be deleted while a program is using the CSV file.
	 */
	static final class FileLocks {

		/** Keeps the CSV file reserved until it is closed. */
		interface Hold extends AutoCloseable {
			@Override
			void close() throws IOException;
		}

		private static final long FILE_BYTE = 8;
		private static final long FIRST_RECORD_BYTE = 1024;
		private static long maxWaitMillis = 5 * 60_000; // so that a program that hangs does not stop all others

		// One object per file in the whole process: on Linux and macOS, closing a file frees every
		// lock that the process has on it, also those made through another object.
		private static final Map<Path, FileLocks> OPEN = new HashMap<>();

		private final Path path;
		private final RandomAccessFile file; // unlike a FileChannel, it stays open when a thread is interrupted
		private final Semaphore turn = new Semaphore(1, true); // for the threads of this process
		private volatile Thread owner; // the thread whose turn it is
		private final Map<Long, FileLock> recordLocks = new HashMap<>();
		private int users = 0;

		private FileLocks(Path path) throws IOException {
			this.path = path;
			this.file = new RandomAccessFile(path.toFile(), "rw");
		}

		/** Waits until nobody else is using the CSV file, and reserves it for one read or write. */
		static Hold reserve(Path csvFile, boolean writing) throws IOException {
			Path realFile = realPath(csvFile, writing);
			FileLocks locks;
			try {
				locks = open(realFile);
			} catch (FileNotFoundException e) {
				// In a read-only folder, such as on a CD, there is no lock file and nobody writes.
				if (!writing && !Files.isWritable(realFile.getParent())) return () -> {};
				throw e;
			}
			try {
				Hold hold = locks.reserve(writing);
				return () -> {
					try {
						hold.close();
					} finally {
						locks.close();
					}
				};
			} catch (IOException | RuntimeException e) {
				locks.close();
				throw e;
			}
		}

		/** The same path for everybody, however they wrote it. A file to be written may not exist yet. */
		private static Path realPath(Path csvFile, boolean writing) throws IOException {
			try {
				return csvFile.toRealPath();
			} catch (NoSuchFileException e) {
				if (!writing) throw e;
				Path absolute = csvFile.toAbsolutePath();
				return absolute.getParent().toRealPath().resolve(absolute.getFileName());
			}
		}

		/** Opens the locks of a CSV file, given by its real path. Every open() needs one close(). */
		static FileLocks open(Path realFile) throws IOException {
			Path path = realFile.resolveSibling(realFile.getFileName() + ".lock");
			synchronized (OPEN) {
				FileLocks locks = OPEN.get(path);
				if (locks == null) {
					locks = new FileLocks(path);
					OPEN.put(path, locks);
				}
				locks.users++;
				return locks;
			}
		}

		void close() throws IOException {
			synchronized (OPEN) {
				if (--users > 0) return;
				OPEN.remove(path);
				file.close();
			}
		}

		/** Waits for the turn of this thread. The hold may be closed by another thread. */
		Hold reserve(boolean writing) throws IOException {
			if (owner == Thread.currentThread()) {
				// Waiting would never end, as this thread itself has to close the other one first.
				throw new IllegalStateException(csvName() + " is still open in this thread; close that CSVReader or CSVWriter first");
			}
			long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(maxWaitMillis);
			FileLock lock = null;
			boolean done = false;
			try {
				if (!turn.tryAcquire(maxWaitMillis, TimeUnit.MILLISECONDS)) throw tookTooLong();
				try {
					while ((lock = file.getChannel().tryLock(FILE_BYTE, 1, false)) == null) {
						if (System.nanoTime() > end) throw tookTooLong();
						Thread.sleep(5);
					}
					if (writing) nextVersion(); // before the write, so that a crash cannot hide it from others
					owner = Thread.currentThread();
					done = true;
				} finally {
					if (!done) {
						if (lock != null) lock.release();
						turn.release();
					}
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new InterruptedIOException("Interrupted while waiting for " + csvName());
			}
			FileLock held = lock;
			return () -> {
				owner = null;
				try {
					held.release();
				} finally {
					turn.release();
				}
			};
		}

		private String csvName() {
			String name = path.getFileName().toString();
			return name.substring(0, name.length() - ".lock".length());
		}

		private IOException tookTooLong() {
			return new IOException("Waited too long for " + csvName() + ": another reader or writer has not closed it");
		}

		/** The number of writes so far. When it has not changed, neither has the CSV file. */
		synchronized long version() throws IOException {
			if (file.length() < Long.BYTES) return 0;
			file.seek(0);
			return file.readLong();
		}

		private synchronized void nextVersion() throws IOException {
			long next = version() + 1;
			file.seek(0);
			file.writeLong(next);
		}

		/** The byte that stands for a record: a 62-bit hash of its text, the same in every process. */
		static long byteOf(List<String> texts) {
			long hash = 0xcbf29ce484222325L;
			for (String text : texts) {
				for (int i = 0; i < text.length(); i++) hash = (hash ^ text.charAt(i)) * 0x100000001b3L;
				hash = (hash ^ 0x10000) * 0x100000001b3L; // end of field; no character has this value
			}
			hash = (hash ^ (hash >>> 32)) * 0x9E3779B97F4A7C15L;
			return FIRST_RECORD_BYTE + ((hash ^ (hash >>> 29)) >>> 2);
		}

		/** Locks a record without waiting. False when it is locked already, by any process or table. */
		synchronized boolean lockRecord(long recordByte) throws IOException {
			if (recordLocks.containsKey(recordByte)) return false;
			FileLock lock = file.getChannel().tryLock(recordByte, 1, false);
			if (lock == null) return false;
			recordLocks.put(recordByte, lock);
			return true;
		}

		synchronized void unlockRecord(long recordByte) throws IOException {
			FileLock lock = recordLocks.remove(recordByte);
			if (lock != null) lock.release();
		}
	}

	// ---- Date formats given by the caller ----

	/** The extra date formats of a file. Used by CSVTable too, to write dates the way the file does. */
	static final class DateFormats {

		private record Format(DateTimeFormatter formatter, FieldType type) {}

		private final List<Format> formats = new ArrayList<>();

		DateFormats(String... patterns) {
			for (String pattern : patterns) formats.add(create(pattern));
		}

		/**
		 * Checks a pattern by writing a sample date with it and reading that back. This catches
		 * mistakes that would lose data, such as hh (12-hour clock) without AM/PM instead of HH.
		 */
		private static Format create(String pattern) {
			LocalDateTime sample = LocalDateTime.of(2001, 11, 23, 14, 35, 46);
			try {
				DateTimeFormatter formatter = new DateTimeFormatterBuilder()
						.parseCaseInsensitive()
						.appendPattern(allowCapitals(pattern))
						.parseDefaulting(ChronoField.ERA, 1) // lets yyyy work with strict checking
						.toFormatter(Locale.ENGLISH)
						.withResolverStyle(ResolverStyle.STRICT); // 02/30/2018 is not a date
				String text = formatter.format(sample);
				Temporal parsed = (Temporal) formatter.parseBest(text, LocalDateTime::from, LocalDate::from, LocalTime::from);
				if (formatter.format(parsed).equals(text)) return new Format(formatter, typeOf(parsed));
			} catch (IllegalArgumentException | DateTimeException e) {
				throw new IllegalArgumentException(describe(pattern), e);
			}
			throw new IllegalArgumentException(describe(pattern));
		}

		/**
		 * Turns DD/MM/YYYY into dd/MM/yyyy. To Java, D is the day of the year and Y a week-based
		 * year, which is hardly ever what is meant. DDD is kept, as it can only be a day of the
		 * year, and so is text in single quotes.
		 */
		private static String allowCapitals(String pattern) {
			StringBuilder result = new StringBuilder(pattern);
			boolean quoted = false;
			int i = 0;
			while (i < pattern.length()) {
				char c = pattern.charAt(i);
				int end = i + 1;
				while (end < pattern.length() && pattern.charAt(end) == c) end++;
				if (c == '\'') {
					if ((end - i) % 2 == 1) quoted = !quoted;
				} else if (!quoted && (c == 'Y' || c == 'D' && end - i <= 2)) {
					for (int k = i; k < end; k++) result.setCharAt(k, Character.toLowerCase(c));
				}
				i = end;
			}
			return result.toString();
		}

		private static String describe(String pattern) {
			return "'" + pattern + "' is not a complete date or time format. Examples: dd/MM/yyyy, "
					+ "MM/dd/yyyy HH:mm:ss, hh:mm a. MM is the month, mm minutes, HH the 24-hour clock.";
		}

		static FieldType typeOf(Temporal value) {
			if (value instanceof LocalDateTime) return FieldType.DATE_TIME;
			return value instanceof LocalDate ? FieldType.DATE : FieldType.TIME;
		}

		/** The value in the first format that fits the whole text, or null when none does. */
		Temporal parse(String text) {
			for (Format format : formats) {
				// Checks the characters first, without the cost of an exception for every other field.
				ParsePosition end = new ParsePosition(0);
				if (format.formatter.parseUnresolved(text, end) == null || end.getIndex() < text.length()) continue;
				try {
					return switch (format.type) {
						case DATE_TIME -> format.formatter.parse(text, LocalDateTime::from);
						case DATE -> format.formatter.parse(text, LocalDate::from);
						default -> format.formatter.parse(text, LocalTime::from);
					};
				} catch (DateTimeException e) {
					// Looks right but does not exist, such as month 13: try the next format.
				}
			}
			return null;
		}

		/** Writes a date or time in the first format of its type, or returns null when there is none. */
		String format(Object value) {
			if (!(value instanceof LocalDateTime || value instanceof LocalDate || value instanceof LocalTime)) return null;
			FieldType type = typeOf((Temporal) value);
			for (Format format : formats) {
				if (format.type != type) continue;
				String text = format.formatter.format((Temporal) value);
				// Skip the format if the day would change: with yy, 1992 would be read back as 2092.
				if (type == FieldType.TIME || dayOf(value).equals(dayOf(parse(text)))) return text;
			}
			return null;
		}

		private static LocalDate dayOf(Object value) {
			if (value instanceof LocalDateTime dateTime) return dateTime.toLocalDate();
			return value instanceof LocalDate date ? date : LocalDate.MIN;
		}
	}
}
