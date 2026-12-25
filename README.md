# 3AsTec CSV

Java classes for CSV file management. **Several programs can safely work on the same CSV file at the same time**, and no external libraries are needed.

```java
try (CSVTable table = CSVTable.loadShared(Path.of("orders.csv"))) {
    table.processAll(4, record -> {                      // 4 threads
        if (record.text("status").equals("new")) {
            table.set(record, "status", "done");         // locks only this record
        }
    });
}                                                        // saves, and keeps the changes of other programs
```

You can run this program several times at once on one file. No change is lost.

## What it does

- **Takes turns.** While one thread or program reads or writes a file, the others wait. Nobody sees a half-written file.
- **Locks single records.** With `loadShared()`, each program locks only the records it works on.
- **Detects types.** Values become `Long`, `BigDecimal`, `Boolean`, `LocalDate`, `LocalTime`, `LocalDateTime` or `String`. Numbers with a leading zero, such as phone numbers, stay text.
- **Reads your date format**, such as `DD/MM/YYYY`, and writes changes back in the same format.
- **Saves safely.** A table is written to a temporary file first, which then replaces the original.
- **Works with Excel and Arabic text.** Files are UTF-8, with a byte order mark so that Excel shows every language correctly.

## Requirements

Java 17 or later.

## The classes

| Class | Use it to |
|---|---|
| `CSVTable` | Load a whole file, go through its records one by one or in batches, change them and save |
| `CSVReader` | Read a file one record at a time, also when it is too large for memory |
| `CSVWriter` | Write a new file row by row |
| `CSV` | Read and write plain text values, without a header or types |

### Read

```java
try (CSVReader reader = new CSVReader(Path.of("people.csv"), "DD/MM/YYYY")) {
    CSVRecord record;
    while ((record = reader.readRecord()) != null) {
        System.out.println(record.text("name") + " " + record.value("born"));
    }
}
```

### Write

```java
try (CSVWriter writer = new CSVWriter(Path.of("people.csv"), List.of("id", "name"))) {
    writer.writeRow(1, "Layla");
    writer.writeRow(2, "Omar");
}
```

### Change

```java
try (CSVTable table = CSVTable.load(Path.of("people.csv"))) {
    CSVRecord record;
    while ((record = table.next()) != null) {
        if (record.value("name") == null) table.set(record, "name", "unknown");
    }
} // the changes are saved here
```

There is a complete program in [examples/Example.java](examples/Example.java). [docs/CSV-classes.txt](docs/CSV-classes.txt) describes every method, the file format rules and the error messages.

## Build

You need only a JDK. These commands work in PowerShell, the Windows command prompt and a Linux or macOS shell:

```
javac --release 17 -encoding UTF-8 -d out src/main/java/com/_3astec/data/csv/*.java
jar --create --file 3astec-csv.jar -C out com
```

Add `3astec-csv.jar` to your project, or copy the four source files into it.

## Test

After the first build command:

```
javac --release 17 -encoding UTF-8 -cp out -d out src/test/java/*.java
java -cp out RunAllTests
```

The tests take about half a minute. They start several Java processes that read and change the same file, and stop one in the middle of its work to check that its locks are freed.

## Limits

- **Tested on Windows 10 with JDK 22, and on Ubuntu 26.04 (in WSL 2) with JDK 17.** It uses only standard Java, but macOS has not been tested yet.
- **Use files on a local disk.** Locks on network folders are not always reliable.
- **Other programs do not wait.** Excel, for example, ignores the locks. If it changes a record that your program also changed in a shared table, `save()` reports it and leaves the file as it is.
- **Reads wait for each other too.** Only one program or thread reads or writes a file at a time.
- **Locking many records at once is slow:** about 1 second for 5,000 records, but 7 seconds for 20,000. Save or unlock every few thousand.
- **A `.lock` file stays next to each CSV file**, such as `orders.csv.lock`. Do not delete it while a program is using the CSV file.

## Tested with real data

The [OurAirports](https://ourairports.com/data/) list, which is in the public domain, has 86,601 records with 19 columns. It was read in about 1 second on an ordinary PC and saved again. A separate Python program then compared the two files: all 1,645,419 values were identical.

## Paid work

The classes are free to use. If you need them adapted to your system, or other software built around your data, contact Amr AlKhuffash at 3AsTec:

- Email: [amralkhuffash@hotmail.com](mailto:amralkhuffash@hotmail.com)
- Phone and WhatsApp: [+962 77 513 9444](https://wa.me/962775139444)
- LinkedIn: [amr-a-alkhuffash-aak76](https://www.linkedin.com/in/amr-a-alkhuffash-aak76)

## Licence

[Apache License 2.0](LICENSE). Copyright 2026 Amr A. AlKhuffash.
