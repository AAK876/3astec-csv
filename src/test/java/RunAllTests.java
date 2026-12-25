// Copyright 2026 Amr A. AlKhuffash
// SPDX-License-Identifier: Apache-2.0

/** Runs every test. The exit code is 1 when something failed. */
public class RunAllTests {
	public static void main(String[] args) throws Exception {
		Check.run("Reading", ReaderTest::test);
		Check.run("Date formats", DateFormatTest::test);
		Check.run("Writing and batches", WriterTableTest::test);
		Check.run("Changing and saving", SaveTest::test);
		Check.run("Waiting for each other", WaitingTest::test);
		Check.run("Sharing between programs", SharingTest::test);

		System.out.println(Check.failures() == 0 ? "All tests passed" : Check.failures() + " checks FAILED");
		System.exit(Check.failures() == 0 ? 0 : 1);
	}
}
