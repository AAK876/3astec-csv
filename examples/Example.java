// Copyright 2026 Amr A. AlKhuffash
// SPDX-License-Identifier: Apache-2.0

import com._3astec.data.csv.CSVReader;
import com._3astec.data.csv.CSVReader.CSVRecord;
import com._3astec.data.csv.CSVTable;
import com._3astec.data.csv.CSVWriter;
import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

public class Example {
    public static void main(String[] args) throws IOException {
        Path file = Path.of("people.csv");

        // Create a file
        try (CSVWriter writer = new CSVWriter(file, List.of("id", "name", "born"))) {
            writer.writeRow(1, "Layla", LocalDate.of(1992, 3, 8));
            writer.writeRow(2, "Omar", null);
            writer.writeRow(3, "Nadia", LocalDate.of(1997, 1, 30));
        }

        // Change it. The changes are saved at the end of the try block.
        try (CSVTable table = CSVTable.load(file)) {
            CSVRecord record;
            while ((record = table.next()) != null) {
                if (record.value("born") == null) {
                    table.set(record, "born", LocalDate.of(1974, 6, 21));
                }
            }
            table.add(4, "Sami", null);
        }

        // Go through a table in batches
        CSVTable table = CSVTable.load(file);
        List<CSVRecord> batch;
        while (!(batch = table.nextBatch(3)).isEmpty()) {
            System.out.println("Batch of " + batch.size());
        }

        // Read one record at a time
        try (CSVReader reader = new CSVReader(file)) {
            CSVRecord record;
            while ((record = reader.readRecord()) != null) {
                System.out.println(record.text("name") + " " + record.value("born"));
            }
        }
    }
}
