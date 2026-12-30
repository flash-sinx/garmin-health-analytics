import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

/** Offline analytics for GarminFetch snapshots. Contains no authentication or networking. */
public class GarminAnalytics {
    private static final Pattern FILE = Pattern.compile(
        "(sleep|hrv|wellness|steps|stress|body-battery|vo2-max)_(\\d{4}-\\d{2}-\\d{2})_(\\d{4}-\\d{2}-\\d{2})\\.json");
    private static final long MAX_BYTES = 32L * 1024 * 1024;
    enum Metric {
        SLEEP_HOURS("Sleep duration", "h"), SLEEP_SCORE("Sleep score", "/100"),
        BEDTIME_AFTER_NOON("Sleep start (hours after noon)", "h"), WAKE_AFTER_NOON("Sleep end (hours after noon)", "h"),
        HRV("Overnight HRV", "ms"), RESTING_HR("Resting heart rate", "bpm"),
        SLEEP_RESPIRATION("Sleep respiration", "breaths/min"), STEPS("Steps", "steps"),
        STRESS("Average Garmin stress", "/100"), BB_MAX("Daily Body Battery max", "/100"),
        BB_MIN("Daily Body Battery min", "/100"), BB_CHARGED("Body Battery charged", "points"),
        BB_DRAINED("Body Battery drained", "points"), UNKNOWN_STRESS("Uncategorized stress time", "%");
        final String title, unit;
        Metric(String title, String unit) { this.title = title; this.unit = unit; }
    }
    record Observation(double value, LocalDate snapshotEnd, boolean partial, int priority) {}
    record Stat(int n, double mean, double median, double min, double max) {}
    static final class Dataset {
        final TreeMap<LocalDate, EnumMap<Metric, Observation>> days = new TreeMap<>();
        LocalDate earliest, latestComplete;
        int files;
        void noteRange(LocalDate start, LocalDate end) {
            if (earliest == null || start.isBefore(earliest)) earliest = start;
            LocalDate complete = end.minusDays(1);
            if (latestComplete == null || complete.isAfter(latestComplete)) latestComplete = complete;
        }
        void put(LocalDate date, LocalDate snapshotEnd, int priority, Metric metric, Double value) {
            if (value == null || !Double.isFinite(value) || value < 0) return;
            if (date.isAfter(snapshotEnd)) return;
            boolean partial = !date.isBefore(snapshotEnd);
            var day = days.computeIfAbsent(date, k -> new EnumMap<>(Metric.class));
            var old = day.get(metric);
            // Prefer a completed-day value, then newer snapshots; direct metrics win on ties.
            if (old == null || (old.partial && !partial) ||
                (old.partial == partial && (snapshotEnd.isAfter(old.snapshotEnd) ||
                    (snapshotEnd.equals(old.snapshotEnd) && priority > old.priority))))
                day.put(metric, new Observation(value, snapshotEnd, partial, priority));
        }
        Double value(LocalDate date, Metric metric) {
            Observation o = days.getOrDefault(date, new EnumMap<>(Metric.class)).get(metric);
            return o == null || o.partial ? null : o.value;
        }
    }

    static Object field(Object obj, String... keys) {
        for (String key : keys) {
            if (!(obj instanceof Map<?, ?> m)) return null;
            obj = m.get(key);
        }
        return obj;
    }
    static Double number(Object obj, String... keys) {
        Object val = field(obj, keys);
        return val instanceof Number n ? n.doubleValue() : null;
    }
    static Double positive(Double d) { return d != null && d > 0 ? d : null; }
    static Double score(Double d) { return d != null && d >= 0 && d <= 100 ? d : null; }
    static Double scaled(Double d, double factor) { return d == null ? null : d * factor; }
    // Garmin's "local" epoch timestamps encode local wall clock milliseconds.
    // Anchor at noon so late-evening and post-midnight bedtimes remain adjacent.
    static Double clockAfterNoon(Double millis) {
        if (millis == null || !Double.isFinite(millis) || millis <= 0) return null;
        LocalTime t = Instant.ofEpochMilli(millis.longValue()).atOffset(ZoneOffset.UTC).toLocalTime();
        return ((t.toSecondOfDay()/3600.0)-12+24)%24;
    }
    static boolean isTrue(Object obj, String key) { return Boolean.TRUE.equals(field(obj, key)); }
    static void ingest(Dataset ds, String name, String json) {
        var match = FILE.matcher(name);
        if (!match.matches()) return;
        String type = match.group(1);
        LocalDate start = LocalDate.parse(match.group(2)), end = LocalDate.parse(match.group(3));
        if (start.isAfter(end)) throw new IllegalArgumentException("Invalid snapshot date range");
        ds.noteRange(start, end); ds.files++;
        Object root = new Json(json).parse();
        Object rows = switch (type) {
            case "wellness" -> field(root, "data");
            case "hrv" -> field(root, "hrvSummaries");
            default -> root;
        };
        if (!(rows instanceof List<?> list)) return;
        for (Object row : list) {
            Object rawDate = field(row, type.equals("body-battery") ? "date" : "calendarDate");
            if (!(rawDate instanceof String dateText)) continue;
            LocalDate date = LocalDate.parse(dateText);
            if (date.isBefore(start) || date.isAfter(end)) continue;
            switch (type) {
                case "sleep" -> {
                    ds.put(date, end, 2, Metric.SLEEP_HOURS, scaled(positive(number(row, "sleepTimeSeconds")), 1.0/3600));
                    // Sleep score/respiration are meaningful only when a sleep duration exists.
                    if (positive(number(row, "sleepTimeSeconds")) != null) {
                        ds.put(date, end, 2, Metric.SLEEP_SCORE, score(number(row, "sleepScores", "overall", "value")));
                        // Timing must be derived from a recorded sleep window, never from missing placeholders.
                        ds.put(date, end, 2, Metric.BEDTIME_AFTER_NOON, clockAfterNoon(number(row, "sleepStartTimestampLocal")));
                        ds.put(date, end, 2, Metric.WAKE_AFTER_NOON, clockAfterNoon(number(row, "sleepEndTimestampLocal")));
                        ds.put(date, end, 2, Metric.SLEEP_RESPIRATION, positive(number(row, "averageRespirationValue")));
                    }
                }
                case "hrv" -> ds.put(date, end, 2, Metric.HRV, positive(number(row, "lastNightAvg")));
                case "wellness" -> {
                    if (!isTrue(row, "includesWellnessData")) continue;
                    ds.put(date, end, 2, Metric.RESTING_HR, positive(number(row, "heartRate", "restingValue")));
                    ds.put(date, end, 1, Metric.STEPS, number(row, "movement", "steps", "value"));
                    ds.put(date, end, 2, Metric.STRESS, score(number(row, "stress", "avgLevel")));
                    ds.put(date, end, 2, Metric.BB_MAX, score(number(row, "bodyBattery", "maxValue")));
                    ds.put(date, end, 2, Metric.BB_MIN, score(number(row, "bodyBattery", "minValue")));
                    ds.put(date, end, 1, Metric.BB_CHARGED, number(row, "bodyBattery", "chargedValue"));
                    ds.put(date, end, 1, Metric.BB_DRAINED, number(row, "bodyBattery", "drainedValue"));
                    ds.put(date, end, 2, Metric.UNKNOWN_STRESS, score(scaled(number(row, "stress", "uncategorizedProportion"), 100)));
                }
                case "steps" -> ds.put(date, end, 2, Metric.STEPS, number(row, "totalSteps"));
                case "stress" -> ds.put(date, end, 1, Metric.STRESS, score(number(row, "values", "overallStressLevel")));
                case "body-battery" -> {
                    Object readings = field(row, "bodyBatteryValuesArray");
                    // A zero charge is valid if there is actual battery data; empty days are not zeros.
                    if (readings instanceof List<?> r && r.stream().anyMatch(x -> x instanceof List<?> pair && pair.size() > 1 && pair.get(1) instanceof Number)) {
                        ds.put(date, end, 2, Metric.BB_CHARGED, number(row, "charged"));
                        ds.put(date, end, 2, Metric.BB_DRAINED, number(row, "drained"));
                    }
                }
                default -> { /* VO2 max estimates have distinct sports; not mixed into daily baseline. */ }
            }
        }
    }
    static String readBounded(InputStream in) throws IOException {
        byte[] bytes = in.readNBytes((int)MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES) throw new IOException("Snapshot JSON exceeds size limit");
        return new String(bytes, StandardCharsets.UTF_8);
    }
    static void load(Dataset ds, Path path) throws IOException {
        if (Files.isDirectory(path)) {
            try (var files = Files.list(path)) {
                for (Path p : files.sorted().toList()) {
                    if (Files.isRegularFile(p) && FILE.matcher(p.getFileName().toString()).matches())
                        try (var in = Files.newInputStream(p)) { ingest(ds, p.getFileName().toString(), readBounded(in)); }
                }
            }
        } else {
            try (var zip = new ZipFile(path.toFile())) {
                for (var entry : Collections.list(zip.entries())) {
                    String name = entry.getName().replace('\\', '/');
                    name = name.substring(name.lastIndexOf('/')+1);
                    if (!entry.isDirectory() && FILE.matcher(name).matches())
                        try (var in = zip.getInputStream(entry)) { ingest(ds, name, readBounded(in)); }
                }
            }
        }
    }
    static List<Double> values(Dataset ds, Metric metric, LocalDate start, LocalDate end) {
        List<Double> out = new ArrayList<>();
        for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
            Double val = ds.value(d, metric);
            if (val != null) out.add(val);
        }
        return out;
    }
    static Stat stats(List<Double> values) {
        if (values.isEmpty()) return null;
        List<Double> s = values.stream().sorted().toList();
        int n = s.size();
        double median = n % 2 == 0 ? (s.get(n/2-1)+s.get(n/2))/2 : s.get(n/2);
        return new Stat(n, s.stream().mapToDouble(x -> x).average().orElseThrow(), median, s.getFirst(), s.getLast());
    }
    static String fmt(Double x) { return x == null ? "" : String.format(Locale.ROOT, "%.2f", x); }
    static long span(LocalDate start, LocalDate end) { return java.time.temporal.ChronoUnit.DAYS.between(start,end)+1; }

    record Correlation(int n, Double r) {}
    static Correlation correlation(Dataset ds, Metric x, Metric y, LocalDate start, LocalDate end) {
        List<Double> xs = new ArrayList<>(), ys = new ArrayList<>();
        for (LocalDate d=start; !d.isAfter(end); d=d.plusDays(1)) {
            Double a=ds.value(d,x), b=ds.value(d,y);
            if (a!=null && b!=null) { xs.add(a); ys.add(b); }
        }
        int n=xs.size();
        if (n<14) return new Correlation(n,null);
        double mx=stats(xs).mean, my=stats(ys).mean, xx=0, yy=0, xy=0;
        for(int i=0;i<n;i++) { double a=xs.get(i)-mx,b=ys.get(i)-my; xx+=a*a; yy+=b*b; xy+=a*b; }
        return new Correlation(n,xx==0||yy==0 ? null : xy/Math.sqrt(xx*yy));
    }
    static void report(Dataset ds, LocalDate from, LocalDate to, Path target) throws IOException {
        Files.createDirectories(target);
        StringBuilder csv = new StringBuilder("date");
        for (Metric m : Metric.values()) csv.append(",").append(m.name().toLowerCase(Locale.ROOT));
        csv.append(",quality_flag\n");
        for (LocalDate d=from; !d.isAfter(to); d=d.plusDays(1)) {
            csv.append(d);
            for (Metric m:Metric.values()) csv.append(",").append(fmt(ds.value(d,m)));
            Double unknown=ds.value(d, Metric.UNKNOWN_STRESS);
            csv.append(",").append(unknown!=null && unknown>=30 ? "high_uncategorized_stress_time" : "").append("\n");
        }
        Files.writeString(target.resolve("daily.csv"),csv);
        StringBuilder md = new StringBuilder("# Garmin descriptive report\n\n");
        md.append("Complete calendar dates: ").append(from).append(" to ").append(to)
          .append(" (").append(span(from,to)).append(" days). Latest day of each snapshot is excluded unless a later snapshot confirms it. Missing values are not zero.\n\n");
        md.append("| Metric | Valid days | Mean | Median | Range |\n|---|---:|---:|---:|---:|\n");
        for (Metric m : Metric.values()) {
            var s=stats(values(ds,m,from,to));
            md.append("| ").append(m.title).append(" (").append(m.unit).append(") | ");
            if (s==null) md.append("0 | — | — | — |\n");
            else md.append(s.n).append("/").append(span(from,to)).append(" | ").append(fmt(s.mean)).append(" | ")
                .append(fmt(s.median)).append(" | ").append(fmt(s.min)).append("–").append(fmt(s.max)).append(" |\n");
        }
        LocalDate recent=to.minusDays(6), baselineStart=recent.minusDays(28), baselineEnd=recent.minusDays(1);
        md.append("\n## Recent vs prior baseline\n\nLatest seven completed dates vs preceding 28 dates. At least 4 recent and 14 preceding valid days required (descriptive only, not diagnostic; ideally establish 30–90 days).\n\n");
        md.append("| Metric | Recent mean (n) | Prior mean (n) | Difference |\n|---|---:|---:|---:|\n");
        for (Metric m:Metric.values()) {
            var a=stats(values(ds,m,recent,to)); var b=stats(values(ds,m,baselineStart,baselineEnd));
            md.append("| ").append(m.title).append(" | ").append(a==null?"—":fmt(a.mean)+" ("+a.n+")").append(" | ")
                .append(b==null?"—":fmt(b.mean)+" ("+b.n+")").append(" | ")
                .append(a!=null&&b!=null&&a.n>=4&&b.n>=14?fmt(a.mean-b.mean):"Insufficient history").append(" |\n");
        }
        md.append("\n## Exploratory correlations\n\nSame-date Pearson r; minimum 14 paired records, not evidence of causation.\n\n");
        for (Metric[] pair : List.of(new Metric[]{Metric.SLEEP_HOURS,Metric.HRV},new Metric[]{Metric.SLEEP_HOURS,Metric.RESTING_HR},new Metric[]{Metric.HRV,Metric.RESTING_HR})) {
            var r=correlation(ds,pair[0],pair[1],from,to);
            md.append("- ").append(pair[0].title).append(" vs ").append(pair[1].title).append(": ")
              .append(r.r==null?"insufficient paired data or constant series":"r="+fmt(r.r)).append(" (n=").append(r.n).append(")\n");
        }
        var flags=new ArrayList<LocalDate>();
        for(LocalDate d=from;!d.isAfter(to);d=d.plusDays(1)){
            var unknown=ds.value(d,Metric.UNKNOWN_STRESS); if(unknown!=null&&unknown>=30) flags.add(d);
        }
        md.append("\n## Data quality and limitations\n\n")
          .append("- Dates with at least 30% uncategorized stress time: ").append(flags.isEmpty()?"none observed":flags).append(". This is a heuristic, not verified watch-wear time.\n")
          .append("- Garmin-derived heart rate/HRV and respiration depend on optical sensor quality. Stress, Body Battery, sleep stages/scores are algorithmic estimates. The report is not a medical assessment.\n")
          .append("- Sleep start/end are local wall-clock hours after noon (12 corresponds to midnight); daytime sleep can cross the anchor. Activity FIT files, VO2 max by sport and anomaly classification are not included in this version.\n");
        Files.writeString(target.resolve("summary.md"),md);
    }
    static void selfTest() throws Exception {
        Dataset ds=new Dataset();
        ingest(ds,"hrv_2025-01-01_2025-01-02.json","{\"hrvSummaries\":[{\"calendarDate\":\"2025-01-01\",\"lastNightAvg\":30},{\"calendarDate\":\"2025-01-02\",\"lastNightAvg\":40}]}");
        ingest(ds,"hrv_2025-01-01_2025-01-03.json","{\"hrvSummaries\":[{\"calendarDate\":\"2025-01-01\",\"lastNightAvg\":null},{\"calendarDate\":\"2025-01-02\",\"lastNightAvg\":42},{\"calendarDate\":\"2025-01-03\",\"lastNightAvg\":99}]}");
        ingest(ds,"steps_2025-01-01_2025-01-03.json","[{\"calendarDate\":\"2025-01-01\",\"totalSteps\":0}]");
        if(ds.value(LocalDate.parse("2025-01-01"),Metric.HRV)!=30 ||
           ds.value(LocalDate.parse("2025-01-02"),Metric.HRV)!=42 ||
           ds.value(LocalDate.parse("2025-01-03"),Metric.HRV)!=null ||
           ds.value(LocalDate.parse("2025-01-01"),Metric.STEPS)!=0)
           throw new AssertionError("Deduplication, null, zero or partial-day test failed");
        var s=stats(List.of(1.0,3.0,5.0,7.0));
        if(s.mean!=4||s.median!=4) throw new AssertionError("Statistics test failed");
        var local = Instant.parse("2025-01-01T01:30:00Z").toEpochMilli();
        if(clockAfterNoon((double)local)!=13.5) throw new AssertionError("Sleep clock anchor failed");
        if(correlation(ds,Metric.HRV,Metric.STEPS,LocalDate.parse("2025-01-01"),LocalDate.parse("2025-01-02")).r!=null)
            throw new AssertionError("Correlation gate failed");
        Path out=Files.createTempDirectory("garmin-synthetic-report");
        try { report(ds,ds.earliest,ds.latestComplete,out);
            if(!Files.readString(out.resolve("summary.md")).contains("Insufficient history")) throw new AssertionError("Report gate failed");
        } finally { Files.deleteIfExists(out.resolve("daily.csv"));Files.deleteIfExists(out.resolve("summary.md"));Files.deleteIfExists(out); }
        System.out.println("Synthetic analytics tests passed.");
    }
    public static void main(String[] args) throws Exception {
        if(args.length==1&&args[0].equals("--self-test")) { selfTest(); return; }
        Path output=Path.of("analytics-output"); LocalDate from=null,to=null; Dataset ds=new Dataset();
        for(int i=0;i<args.length;i++) {
            switch(args[i]){
                case "--output" -> output=Path.of(args[++i]);
                case "--from" -> from=LocalDate.parse(args[++i]);
                case "--to" -> to=LocalDate.parse(args[++i]);
                default -> load(ds,Path.of(args[i]));
            }
        }
        if(ds.files==0||ds.latestComplete==null) throw new IllegalArgumentException("Supply one or more GarminFetch ZIP files or directories");
        if(from==null) from=ds.earliest; if(to==null) to=ds.latestComplete;
        if(from.isAfter(to)||to.isAfter(ds.latestComplete)||span(from,to)>3660) throw new IllegalArgumentException("Invalid completed-date range");
        report(ds,from,to,output);
        System.out.println("Private descriptive report created; no health values printed.");
    }

    /** Small strict JSON reader; avoids a build dependency for Java source-file mode. */
    static final class Json {
        final String input; int i; int depth;
        Json(String input){this.input=input;}
        Object parse(){Object v=value(); ws(); if(i!=input.length()) fail(); return v;}
        void ws(){while(i<input.length()&&Character.isWhitespace(input.charAt(i)))i++;}
        boolean eat(char c){ws(); if(i<input.length()&&input.charAt(i)==c){i++;return true;}return false;}
        void require(char c){if(!eat(c))fail();}
        void fail(){throw new IllegalArgumentException("Invalid JSON");}
        Object value(){
            ws(); if(i>=input.length()||++depth>128)fail();
            try {
                char c=input.charAt(i);
                if(c=='{'){i++;Map<String,Object> m=new LinkedHashMap<>();if(eat('}'))return m;do{String k=string();require(':');m.put(k,value());}while(eat(','));require('}');return m;}
                if(c=='['){i++;List<Object> a=new ArrayList<>();if(eat(']'))return a;do{a.add(value());}while(eat(','));require(']');return a;}
                if(c=='"')return string();
                for(String literal:List.of("true","false","null"))if(input.startsWith(literal,i)){i+=literal.length();return literal.equals("null")?null:literal.equals("true");}
                int start=i;while(i<input.length()&&"-+0123456789.eE".indexOf(input.charAt(i))>=0)i++;
                if(start==i)fail();String n=input.substring(start,i);
                if(!n.matches("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?"))fail();
                return Double.valueOf(n);
            } finally{depth--;}
        }
        String string(){require('"');StringBuilder b=new StringBuilder();while(i<input.length()){
            char c=input.charAt(i++);if(c=='"')return b.toString();if(c<32)fail();
            if(c=='\\'){if(i>=input.length())fail();char e=input.charAt(i++);switch(e){
                case '"','\\','/' -> b.append(e);
                case 'b' -> b.append('\b');case 'f' -> b.append('\f');case 'n' -> b.append('\n');case 'r' -> b.append('\r');case 't' -> b.append('\t');
                case 'u' -> {if(i+4>input.length())fail();b.append((char)Integer.parseInt(input.substring(i,i+4),16));i+=4;}
                default -> fail();
            }}else b.append(c);
        }fail();return "";}
    }
}
