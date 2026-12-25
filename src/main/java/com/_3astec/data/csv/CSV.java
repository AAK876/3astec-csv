// Copyright 2026 Amr A. AlKhuffash
// SPDX-License-Identifier: Apache-2.0

package com._3astec.data.csv;

import java.io.IOException;
import java.io.PushbackReader;
import java.io.Reader;
import java.io.Writer;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads and writes CSV text as described in RFC 4180:
 *   - fields are separated by commas, rows by CRLF (LF alone is also accepted when reading)
 *   - a field containing a comma, quote or line break is wrapped in double quotes
 *   - a double quote inside a quoted field is written twice ("")
 * A UTF-8 byte order mark at the start is skipped, so files saved by Excel load correctly.
 */
public final class CSV {
	private CSV() {}

	/** Parses all rows. Each row is a list of field values, exactly as written (no trimming). */
	public static List<List<String>> parse(Reader reader) throws IOException {
		PushbackReader in = new PushbackReader(reader, 1);
		List<List<String>> rows = new ArrayList<>();
		List<String> row = new ArrayList<>();
		StringBuilder field = new StringBuilder();
		boolean inQuotes = false;
		boolean rowHasData = false; // distinguishes an empty last line from a row with one empty field
		int line = 1;

		int c = in.read();
		if (c == '﻿') c = in.read(); // skip byte order mark

		for (; c != -1; c = in.read()) {
			if (inQuotes) {
				if (c == '"') {
					int next = in.read();
					if (next == '"') {
						field.append('"'); // escaped quote
					} else {
						inQuotes = false;
						if (next != -1) in.unread(next);
					}
				} else {
					if (c == '\n') line++;
					field.append((char) c);
				}
				continue;
			}

			switch (c) {
				case ',' -> {
					row.add(field.toString());
					field.setLength(0);
					rowHasData = true;
				}
				case '\r', '\n' -> {
					if (c == '\r') {
						int next = in.read();
						if (next != '\n' && next != -1) in.unread(next);
					}
					if (rowHasData || field.length() > 0) {
						row.add(field.toString());
						rows.add(row);
					}
					row = new ArrayList<>();
					field.setLength(0);
					rowHasData = false;
					line++;
				}
				case '"' -> {
					if (field.length() > 0) {
						throw new IOException("CSV line " + line + ": a quote may only start a field; write \"\" inside quoted text");
					}
					inQuotes = true;
					rowHasData = true;
				}
				default -> {
					field.append((char) c);
					rowHasData = true;
				}
			}
		}

		if (inQuotes) throw new IOException("CSV line " + line + ": quoted field is never closed");
		if (rowHasData || field.length() > 0) {
			row.add(field.toString());
			rows.add(row);
		}
		return rows;
	}

	/** Writes rows as CSV, quoting only the fields that need it. Null is written as an empty field. */
	public static void write(Writer out, List<List<String>> rows) throws IOException {
		for (List<String> row : rows) {
			for (int i = 0; i < row.size(); i++) {
				if (i > 0) out.write(',');
				out.write(quoteIfNeeded(row.get(i)));
			}
			out.write("\r\n");
		}
	}

	static String quoteIfNeeded(String value) {
		if (value == null) return "";
		boolean needsQuotes = value.isEmpty() ? false
				: value.indexOf(',') >= 0 || value.indexOf('"') >= 0
				|| value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0
				|| Character.isWhitespace(value.charAt(0))
				|| Character.isWhitespace(value.charAt(value.length() - 1));
		return needsQuotes ? '"' + value.replace("\"", "\"\"") + '"' : value;
	}
}
