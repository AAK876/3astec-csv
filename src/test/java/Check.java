// Copyright 2026 Amr A. AlKhuffash
// SPDX-License-Identifier: Apache-2.0

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/** What the tests share. It takes the place of a test library, so that nothing has to be installed. */
final class Check {

	interface Test {
		void run(Path folder) throws Exception;
	}

	private static final AtomicInteger PASSED = new AtomicInteger();
	private static final AtomicInteger FAILED = new AtomicInteger();

	private Check() {}

	/** Runs a test in a new temporary folder, which is deleted afterwards. */
	static void run(String name, Test test) throws Exception {
		int passedBefore = PASSED.get();
		int failedBefore = FAILED.get();
		Path folder = Files.createTempDirectory("3astec-csv-");
		test.run(folder);
		delete(folder); // on Windows this also shows that no file was left open
		System.out.println(name + ": " + (PASSED.get() - passedBefore) + " passed, "
				+ (FAILED.get() - failedBefore) + " failed");
	}

	static int failures() {
		return FAILED.get();
	}

	static void equal(String what, Object expected, Object actual) {
		if (Objects.equals(expected, actual)) {
			PASSED.incrementAndGet();
		} else {
			FAILED.incrementAndGet();
			System.out.println("FAIL " + what + ": expected <" + expected + "> got <" + actual + ">");
		}
	}

	/** The action must throw this type of error, with this text in its message. */
	static void fails(String what, Class<? extends Throwable> type, String text, Callable<?> action) {
		try {
			action.call();
		} catch (Throwable e) {
			boolean expected = type.isInstance(e) && String.valueOf(e.getMessage()).contains(text);
			equal(what + " [" + e + "]", true, expected);
			return;
		}
		equal(what, type.getSimpleName(), "no error");
	}

	/** Starts the main method of a test in a separate Java process. */
	static Process start(Class<?> test, Object... args) throws IOException {
		List<String> command = new ArrayList<>(List.of(
				Path.of(System.getProperty("java.home"), "bin", "java").toString(),
				"-Xmx160m", "-cp", System.getProperty("java.class.path"), test.getName()));
		for (Object arg : args) command.add(arg.toString());
		return new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
	}

	/** Waits for the process and returns what it printed. */
	static String output(Process process) throws Exception {
		String output = new String(process.getInputStream().readAllBytes()).trim();
		return process.waitFor() == 0 ? output : output + " exit code " + process.exitValue();
	}

	/** The contents of a file without its byte order mark, and with | for each CRLF. */
	static String contents(Path file) throws IOException {
		return Files.readString(file).replace("\uFEFF", "").replace("\r\n", "|");
	}

	private static void delete(Path folder) throws IOException {
		List<Path> paths;
		try (Stream<Path> found = Files.walk(folder)) {
			paths = found.sorted(Comparator.reverseOrder()).toList();
		}
		for (Path path : paths) Files.delete(path);
	}
}
