import java.nio.file.*;
import java.time.*;
import java.util.*;

/** Render a private, offline dashboard from GarminAnalytics daily.csv. */
public class GarminDashboard {
    static final String MARKER = "__GARMIN_DASHBOARD_DATA__";
    static String toJson(List<String> lines) {
        if(lines.isEmpty()) throw new IllegalArgumentException("Empty metrics CSV");
        String[] columns = lines.getFirst().split(",",-1);
        if(!columns[0].equals("date")) throw new IllegalArgumentException("Expected normalized Garmin CSV");
        var names = new HashSet<String>();
        for(String c:columns) if(!c.matches("[a-z][a-z0-9_]*")||!names.add(c))
            throw new IllegalArgumentException("Unexpected CSV column");
        TreeMap<LocalDate,String> rows = new TreeMap<>();
        for(String line:lines.subList(1,lines.size())){
            if(line.isBlank())continue;
            String[] parts=line.split(",",-1);
            if(parts.length!=columns.length)throw new IllegalArgumentException("Malformed normalized CSV");
            LocalDate date=LocalDate.parse(parts[0]);
            StringBuilder row=new StringBuilder("{\"date\":\""+date+"\"");
            for(int i=1;i<parts.length;i++){
                String key=columns[i], raw=parts[i];
                row.append(",\"").append(key).append("\":");
                if(key.equals("quality_flag")){
                    if(!raw.isEmpty()&&!raw.equals("high_uncategorized_stress_time"))
                        throw new IllegalArgumentException("Unexpected quality flag");
                    row.append("\"").append(raw).append("\"");
                }else if(raw.isEmpty())row.append("null");
                else {
                    double number=Double.parseDouble(raw);
                    if(!Double.isFinite(number))throw new IllegalArgumentException("Non-finite metric");
                    row.append(Double.toString(number));
                }
            }
            row.append("}");
            if(rows.put(date,row.toString())!=null)throw new IllegalArgumentException("Duplicate CSV date");
        }
        return "["+String.join(",",rows.values())+"]";
    }
    static void selfTest(){
        String result=toJson(List.of("date,hrv,steps,quality_flag","2025-01-01,,0,","2025-01-02,29,12,high_uncategorized_stress_time"));
        if(!result.contains("\"hrv\":null")||!result.contains("\"steps\":0.0")||!result.contains("high_uncategorized_stress_time"))
            throw new AssertionError("Dashboard null and zero test failed");
        try {
            toJson(List.of("date,hrv","2025-01-01,2","2025-01-01,3"));
            throw new AssertionError("Duplicate date should be rejected");
        }catch(IllegalArgumentException expected){}
        System.out.println("Synthetic dashboard tests passed.");
    }
    public static void main(String[] args)throws Exception{
        if(args.length==1&&args[0].equals("--self-test")){selfTest();return;}
        if(args.length!=2&&args.length!=3)throw new IllegalArgumentException("Usage: java src/GarminDashboard.java daily.csv dashboard.html [template]");
        Path input=Path.of(args[0]), output=Path.of(args[1]), template=Path.of(args.length==3?args[2]:"src/dashboard.html");
        String html=Files.readString(template);
        if(html.indexOf(MARKER)<0||html.indexOf(MARKER)!=html.lastIndexOf(MARKER))throw new IllegalArgumentException("Template must have exactly one marker");
        String result=html.replace(MARKER,toJson(Files.readAllLines(input)));
        if(output.getParent()!=null)Files.createDirectories(output.getParent());
        Files.writeString(output,result);
        System.out.println("Offline private dashboard generated; no health values printed.");
    }
}
