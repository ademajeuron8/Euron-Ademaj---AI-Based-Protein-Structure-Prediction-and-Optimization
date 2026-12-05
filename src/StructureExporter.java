import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

public class StructureExporter {
    private record Report(Path html, FileTime modified) { }

    @FunctionalInterface
    interface ReportCopier {
        void copy(Path source, Path target) throws IOException;
    }

    // Merr vetem rezultatet e gjetura; nuk nis asnje kerkim te ri.
    public static Path export(Path exportsRoot, Protein sa, Protein beam, int contactWeight,
                              StopReason beamStopReason) throws IOException {
        return export(exportsRoot, sa, beam, contactWeight, beamStopReason, Files::copy);
    }

    static Path export(Path exportsRoot, Protein sa, Protein beam, int contactWeight,
                       StopReason beamStopReason, ReportCopier copyReportFile) throws IOException {
        if (exportsRoot == null || contactWeight <= 0) {
            throw new IllegalArgumentException("Dosja duhet te jete jo null dhe pesha duhet te jete pozitive.");
        }
        boolean hasSa = sa != null && sa.isComplete();
        boolean hasBeam = beam != null && beam.isComplete();
        if (!hasSa && !hasBeam) {
            throw new IllegalArgumentException("Nuk ka strukture te plote dhe te vlefshme per eksport.");
        }
        String sequence = (hasSa ? sa : beam).getHpSequence();
        if (hasSa && hasBeam && !sequence.equals(beam.getHpSequence())) {
            throw new IllegalArgumentException("Rezultatet duhet te kene te njejten sekuence HP.");
        }
        String beamNote = hasBeam ? "" : "Beam Search nuk ka strukture te plote. Arsyeja: "
                + (beamStopReason == null ? "Nuk ka rezultat." : beamStopReason.getDescription() + ".");
        StringBuilder data = new StringBuilder("{\"sequence\":").append(quote(sequence))
                .append(",\"contactWeight\":").append(contactWeight)
                .append(",\"missingBeamReason\":").append(quote(beamNote)).append(",\"structures\":[");
        if (hasSa) {
            data.append(structureData("Simulated Annealing", "sa.csv", sa, contactWeight));
        }
        if (hasBeam) {
            if (hasSa) {
                data.append(',');
            }
            data.append(structureData("Beam Search", "beam.csv", beam, contactWeight));
        }
        data.append("]}");

        Path root = exportsRoot.toAbsolutePath().normalize();
        Files.createDirectories(root);
        String prefix = "run-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + "-";
        String stagingPrefix = ".pending-";
        Path staging = Files.createTempDirectory(root, stagingPrefix + prefix);
        try {
            if (hasSa) {
                writeNew(staging.resolve("sa.csv"), csv(sa));
            }
            if (hasBeam) {
                writeNew(staging.resolve("beam.csv"), csv(beam));
            }
            // Main i ruan exports/ dhe experiments/ si dosje motra.
            boolean hasReport = copyLatestReport(root.resolveSibling("experiments"), staging, copyReportFile);
            writeNew(staging.resolve("structure.html"), StructureViewer.html(data.toString(), hasReport));

            // Publikoje duke riemertuar dosjen ne te njejtin prind, pa zevendesuar nje eksport.
            Path published = root.resolve(staging.getFileName().toString().substring(stagingPrefix.length()));
            return Files.move(staging, published).resolve("structure.html");
        } catch (IOException | RuntimeException failure) {
            try {
                deleteStagedExport(staging);
            } catch (IOException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    private static boolean copyLatestReport(Path experimentsRoot, Path staging, ReportCopier copier)
            throws IOException {
        Path reportCopy = staging.resolve("report.html");
        Path csvCopy = staging.resolve("results.csv");
        for (Report candidate : newestReports(experimentsRoot)) {
            try {
                copier.copy(candidate.html(), reportCopy);
                if (Files.readString(reportCopy, StandardCharsets.UTF_8).stripTrailing().endsWith("</html>")) {
                    copier.copy(candidate.html().resolveSibling("results.csv"), csvCopy);
                    // Verifiko skedarin e kopjuar qe do te mbetet ne eksport.
                    List<ExperimentRow> rows = ExperimentRow.readCsv(csvCopy);
                    if (!rows.isEmpty() && rows.stream().allMatch(StructureExporter::isValidTrial)) {
                        return true;
                    }
                }
            } catch (IOException ignored) {
                // Raporti eshte opsional: provo eksportin e meparshem para se te vazhdosh pa raport.
            }
            Files.deleteIfExists(csvCopy);
            Files.deleteIfExists(reportCopy);
        }
        return false;
    }

    private static List<Report> newestReports(Path experimentsRoot) {
        ArrayList<Report> reports = new ArrayList<>();
        try (Stream<Path> entries = Files.list(experimentsRoot)) {
            for (Path directory : entries.filter(Files::isDirectory).toList()) {
                Path report = directory.resolve("report.html");
                Path csv = directory.resolve("results.csv");
                if (!Files.isRegularFile(report) || !Files.isRegularFile(csv)) {
                    continue;
                }
                try {
                    reports.add(new Report(report, Files.getLastModifiedTime(report)));
                } catch (IOException ignored) {
                    // Skedari mund te jete fshire ose i paarritshem qe nga listimi.
                }
            }
        } catch (IOException | UncheckedIOException ignored) {
            // Mungesa ose mosleximi i dosjes se eksperimenteve nuk pengon pamjen 3D.
        }
        reports.sort(Comparator.comparing(Report::modified).thenComparing(Report::html).reversed());
        return reports;
    }

    private static boolean isValidTrial(ExperimentRow row) {
        String sequence = row.get("sequence");
        boolean beam = row.get("algorithm").equals("Beam");
        if (row.get("group").isBlank() || row.get("sequence_id").isBlank() || !sequence.matches("[HP]+")
                || (!beam && !row.get("algorithm").equals("SA"))) {
            return false;
        }
        try {
            int weight = Integer.parseInt(row.get("contact_weight"));
            double elapsed = Double.parseDouble(row.get("elapsed_ms"));
            StopReason reason = StopReason.valueOf(row.get("stop_reason"));
            if (weight <= 0 || Integer.parseInt(row.get("length")) != sequence.length()
                    || Long.parseLong(row.get("time_limit_ms")) < 0 || !Double.isFinite(elapsed) || elapsed < 0) {
                return false;
            }
            if (beam ? Integer.parseInt(row.get("beam_width")) <= 0 : Integer.parseInt(row.get("max_iterations")) < 0) {
                return false;
            }
            if (row.get("status").equals("COMPLETE")) {
                int contacts = Integer.parseInt(row.get("hh_contacts"));
                return contacts >= 0 && Long.parseLong(row.get("energy")) == -(long) weight * contacts
                        && (beam ? reason == StopReason.COMPLETED
                                : reason == StopReason.ITERATION_LIMIT || reason == StopReason.TIME_LIMIT);
            }
            return beam && row.get("status").equals("NO_COMPLETE_STRUCTURE")
                    && (reason == StopReason.TIME_LIMIT || reason == StopReason.NO_CANDIDATES)
                    && row.get("energy").isEmpty() && row.get("hh_contacts").isEmpty();
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private static void deleteStagedExport(Path staging) throws IOException {
        try (Stream<Path> files = Files.list(staging)) {
            for (Path file : files.toList()) {
                Files.deleteIfExists(file);
            }
        }
        Files.deleteIfExists(staging);
    }

    private static void writeNew(Path file, String text) throws IOException {
        Files.writeString(file, text, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
    }

    private static String csv(Protein protein) {
        String sequence = protein.getHpSequence();
        StringBuilder csv = new StringBuilder("index,type,x,y,z\n");
        for (int i = 0; i < sequence.length(); i++) {
            Position p = protein.getPosition(i);
            csv.append(i).append(',').append(sequence.charAt(i)).append(',')
                    .append(p.x).append(',').append(p.y).append(',').append(p.z).append('\n');
        }
        return csv.toString();
    }

    private static String structureData(String name, String file, Protein protein, int weight) {
        StringBuilder data = new StringBuilder("{\"name\":").append(quote(name))
                .append(",\"csv\":").append(quote(file))
                // Energjia ruhet si tekst qe JavaScript te mos humbase shifrat e nje long te madh.
                .append(",\"energy\":").append(quote(Long.toString(protein.calculateEnergy(weight))))
                .append(",\"positions\":[");
        int count = protein.getHpSequence().length();
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                data.append(',');
            }
            Position p = protein.getPosition(i);
            data.append('[').append(p.x).append(',').append(p.y).append(',').append(p.z).append(']');
        }
        data.append("],\"bonds\":[");
        for (int i = 0; i < count - 1; i++) {
            if (i > 0) {
                data.append(',');
            }
            data.append('[').append(i).append(',').append(i + 1).append(']');
        }
        data.append("],\"contacts\":[");
        ArrayList<int[]> contacts = protein.getHhContacts();
        for (int i = 0; i < contacts.size(); i++) {
            if (i > 0) {
                data.append(',');
            }
            int[] pair = contacts.get(i);
            data.append('[').append(pair[0]).append(',').append(pair[1]).append(']');
        }
        return data.append("]}").toString();
    }

    private static String quote(String text) {
        return '"' + text.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\r", "\\r").replace("\n", "\\n").replace("<", "\\u003c") + '"';
    }
}
