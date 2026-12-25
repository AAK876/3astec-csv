// Copyright 2026 Amr A. AlKhuffash
// SPDX-License-Identifier: Apache-2.0

package com._3astec.data.csv;

import com._3astec.data.csv.CSVReader.CSVRecord;
import com._3astec.data.csv.CSVReader.FileLocks;
import java.io.BufferedWriter;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Writes a CSV text file one row at a time, in the format that CSVReader reads.
 * Uses only the Java standard library.
 *
 *   try (CSVWriter writer = new CSVWriter(Path.of("out.csv"), List.of("id", "name", "dob"))) {
 *       writer.writeRow(101, "Layla", LocalDate.of(1992, 3, 8));
 *       writer.writeRecord(record); // a record from CSVReader or CSVTable
 *   }
 *
 * An existing file is replaced as soon as the writer is created. Before that, the writer waits
 * until nobody else is reading or writing the file. While it is open, others wait for it, in other
 * threads and in other programs that use these classes, so always close it.
 * The file is UTF-8 with a byte order mark, so Excel shows Arabic text correctly.
 * Threads can share one writer: rows are never mixed up, and writeRecords keeps a batch together.
 */
public final class CSVWriter implements AutoCloseable {
	private final List<String> columns;
	private final char delimiter;
	private final BufferedWriter out;
	private FileLocks.Hold hold; // keeps the file reserved for this writer; null when it is not

	public CSVWriter(Path file, List<String> columns) throws IOException {
		this(file, columns, ',');
	}

	/** Waits for its turn, creates the file and writes the column names as its first line. */
	public CSVWriter(Path file, List<String> columns, char delimiter) throws IOException {
		this(file, checkColumns(columns), CSVReader.checkDelimiter(delimiter), FileLocks.reserve(file, true));
	}

	/** For a file that is reserved already. The writer frees the hold when it is closed; it can be null. */
	CSVWriter(Path file, List<String> columns, char delimiter, FileLocks.Hold hold) throws IOException {
		this.columns = columns;
		this.delimiter = delimiter;
		this.hold = hold;
		try {
			this.out = Files.newBufferedWriter(file, StandardCharsets.UTF_8);
		} catch (IOException | RuntimeException e) {
			free();
			throw e;
		}
		try {
			out.write('\uFEFF');
			writeLine(this.columns);
		} catch (IOException | RuntimeException e) {
			close();
			throw e;
		}
	}

	private static List<String> checkColumns(List<String> columns) {
		if (columns.isEmpty()) throw new IllegalArgumentException("At least one column is needed");
		return List.copyOf(columns);
	}

	/** Writes one row. Give one value per column, in column order; null is written as an empty field. */
	public synchronized void writeRow(Object... values) throws IOException {
		if (values.length != columns.size()) {
			throw new IllegalArgumentException("Got " + values.length + " values for " + columns.size() + " columns");
		}
		List<String> texts = new ArrayList<>(values.length);
		for (Object value : values) texts.add(format(value));
		writeLine(texts);
	}

	/**
	 * Writes a record with its text unchanged. Values are matched by column name, so the file may
	 * have the columns in another order, or only some of them.
	 */
	public synchronized void writeRecord(CSVRecord record) throws IOException {
		List<String> texts = new ArrayList<>(columns.size());
		for (String column : columns) texts.add(record.text(column));
		writeLine(texts);
	}

	/** Writes several records, such as a batch from CSVTable. */
	public synchronized void writeRecords(List<CSVRecord> records) throws IOException {
		for (CSVRecord record : records) writeRecord(record);
	}

	@Override
	public synchronized void close() throws IOException {
		try {
			out.close();
		} finally {
			free();
		}
	}

	private void free() throws IOException {
		FileLocks.Hold held = hold;
		hold = null;
		if (held != null) held.close();
	}

	private void writeLine(List<String> texts) throws IOException {
		if (texts.size() == 1 && texts.get(0).isEmpty()) {
			out.write("\"\""); // otherwise the line would be blank, and readers skip blank lines
		} else {
			for (int i = 0; i < texts.size(); i++) {
				if (i > 0) out.write(delimiter);
				out.write(quoteIfNeeded(texts.get(i)));
			}
		}
		out.write("\r\n");
	}

	/** Dates and times already print in the format CSVReader detects; numbers must not print as 1.0E10. */
	static String format(Object value) {
		if (value == null) return "";
		if (value instanceof BigDecimal number) return number.toPlainString();
		if (value instanceof Double number && Double.isFinite(number)
				|| value instanceof Float small && Float.isFinite(small)) {
			return new BigDecimal(value.toString()).toPlainString();
		}
		return value.toString();
	}

	/** Quotes a field when it has a delimiter, quote, line break, or a space at either end. */
	private String quoteIfNeeded(String text) {
		if (text.isEmpty()) return text;
		boolean needsQuotes = Character.isWhitespace(text.charAt(0))
				|| Character.isWhitespace(text.charAt(text.length() - 1));
		for (int i = 0; i < text.length() && !needsQuotes; i++) {
			char c = text.charAt(i);
			needsQuotes = c == delimiter || c == '"' || c == '\n' || c == '\r';
		}
		return needsQuotes ? '"' + text.replace("\"", "\"\"") + '"' : text;
	}
}
