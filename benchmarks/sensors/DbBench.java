import java.io.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.sql.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.GZIPOutputStream;

/** Isolated JDBC experiment. The caller creates and validates the disposable instance. */
class DbBench {
    static final Path OUT=Path.of(System.getenv("PORTFOLIO_EVIDENCE_DIR"));
    static final String URL=System.getenv("PORTFOLIO_LAB_URL");
    static final String COLS="plant_id,robot_id,device_message_id,sensor_type,measured_value,unit,quality,measured_at,received_at";
    static final String READ="SELECT measured_value,measured_at FROM sensor_reading WHERE plant_id='plant-3' AND sensor_type='TEMPERATURE' ORDER BY measured_at DESC LIMIT 24";
    static Path sql,single;
    static String python;
    static long pid;
    static String uuid;
    static final DateTimeFormatter DATE=DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss");
    record Case(String label,int n,int shape,int workers,int dup,int initial,int interval,String variant,int repeat,boolean warm) {
        int group(){return variant.startsWith("B2x")?Integer.parseInt(variant.substring(3)):1;}
        String id(){return label+"-"+variant+"-r"+repeat;}
        static Case parse(String x){
            String[] s=x.split(",");
            return new Case(s[0],num(s[1]),num(s[2]),num(s[3]),num(s[4]),num(s[5]),num(s[6]),s[7],num(s[8]),s[9].equals("1"));
        }
    }
    static int num(String s){return Integer.parseInt(s);}
    static Connection connect() throws Exception {
        if(!URL.matches("jdbc:mysql://127\\.0\\.0\\.1:\\d+/portfolio_lab\\?.*"))throw new IllegalArgumentException("isolated JDBC URL required");
        var db=DriverManager.getConnection(URL+"&socketTimeout=30000&connectTimeout=5000",System.getenv("SPRING_DATASOURCE_USERNAME"),System.getenv("SPRING_DATASOURCE_PASSWORD"));
        try(var st=db.createStatement(); var rs=st.executeQuery("select database(),@@datadir,@@port,@@version,@@innodb_flush_log_at_trx_commit,@@log_bin,@@transaction_isolation,@@server_uuid,@@innodb_buffer_pool_size,@@pid_file")) {
            rs.next();
            if(!rs.getString(1).equals("portfolio_lab")||!Files.isSameFile(Path.of(rs.getString(2)),Path.of(System.getenv("PORTFOLIO_LAB_DATADIR")))||rs.getInt(3)!=java.net.URI.create(URL.substring(5)).getPort()||!rs.getString(4).equals("8.0.36")||rs.getInt(5)!=1||rs.getInt(6)!=0||!rs.getString(7).equals("REPEATABLE-READ")||rs.getLong(9)!=67108864)throw new SQLException("isolation/settings mismatch");
            if(uuid==null){uuid=rs.getString(8);pid=Long.parseLong(Files.readString(Path.of(rs.getString(10))).trim());}
            else if(!uuid.equals(rs.getString(8)))throw new SQLException("instance changed");
        }
        try(var st=db.createStatement()){st.execute("set time_zone='+00:00'");}
        return db;
    }
    static void statement(Connection db,String q)throws Exception{try(var st=db.createStatement()){st.execute(q);}}
    static void schema(Connection db,Case c)throws Exception{
        statement(db,"DROP TABLE IF EXISTS sensor_reading");
        statement(db,"CREATE TABLE sensor_reading(plant_id varchar(36), robot_id varchar(36), device_message_id varchar(36) NOT NULL, sensor_type varchar(30) NOT NULL, measured_value decimal(14,2),unit varchar(20),quality varchar(10),measured_at datetime,received_at datetime"+(c.shape==1?",source_device_id varchar(36)":"")+",UNIQUE(device_message_id"+(c.shape==1?"":",sensor_type")+")"+(c.variant.equals("B3")?",INDEX plant_type_time(plant_id,sensor_type,measured_at), INDEX robot_time(robot_id,measured_at)":"")+") ENGINE=InnoDB");
    }
    record Msg(int key,String id,LocalDateTime at,Map<String,Object> data){}
    static Msg make(int key){
        Random random=new Random(1126L+key*104729L);
        String id=new UUID(random.nextLong(),random.nextLong()).toString();
        LocalDateTime at=LocalDateTime.of(2026,7,23,0,0).plusSeconds(key);
        Map<String,Object> data=new HashMap<>();
        data.put("plantId","plant-"+Math.floorMod(key,10));data.put("robotId","robot-"+Math.floorMod(key,10));
        data.put("sourceDeviceId","source-"+Math.floorMod(key,10));data.put("quality","GOOD");data.put("deviceMessageId",id);
        data.put("measuredAt",at);data.put("receivedAt",at.plusSeconds(1));
        for(String x:SensorWrites.VALUE)data.put(x,BigDecimal.valueOf(2000+random.nextInt(3000),2));
        return new Msg(key,id,at,data);
    }
    static int type(Case c, Msg m,int s){return c.shape==1?(c.interval>0||c.label.equals("light10s")?3:Math.floorMod(m.key,4)):s;}
    static void bindType(Map<String,Object> data,int s){
        data.put("sensorType",SensorWrites.TYPE[s]);data.put("measuredValue",data.get(SensorWrites.VALUE[s]));data.put("unit",SensorWrites.UNIT[s]);
    }
    static List<Msg> input(Case c){
        List<Msg> rows=new ArrayList<>();
        for(int i=0;i<c.n;i++){
            int pos=i%100;
            // Evenly spaced duplicate deliveries, each repeats the exact preceding payload.
            boolean duplicate=pos>0 && (pos*c.dup)/99!=((pos-1)*c.dup)/99;
            Msg m=duplicate?rows.get(i-1):make(i);
            if(c.label.equals("light10s")){
                var at=LocalDateTime.of(2026,7,23,0,0).plusSeconds(i*10L);
                m.data.put("plantId","plant-0");m.data.put("robotId","robot-0");m.data.put("sourceDeviceId","source-0");
                m.data.put("measuredAt",at);m.data.put("receivedAt",at.plusSeconds(1));m=new Msg(i,m.id,at,m.data);
            }
            rows.add(m);
        }
        return rows;
    }
    static String canonical(Case c,Msg m,int s){
        var d=m.data;int t=type(c,m,s);
        String line=String.join("|",d.get("plantId").toString(),d.get("robotId").toString(),m.id,SensorWrites.TYPE[t],d.get(SensorWrites.VALUE[t]).toString(),SensorWrites.UNIT[t],"GOOD",m.at.format(DATE),m.at.plusSeconds(1).format(DATE));
        return c.shape==1?line+"|"+d.get("sourceDeviceId"):line;
    }
    static MessageDigest sha()throws Exception{return MessageDigest.getInstance("SHA-256");}
    static void add(MessageDigest digest,String line){digest.update((line+"\n").getBytes(StandardCharsets.UTF_8));}
    static String digest(MessageDigest d){return HexFormat.of().formatHex(d.digest());}
    static Path query(Case c){return c.shape==1?single:sql.resolve(c.variant.equals("B0")?"before.sql":"after.sql");}
    static TreeMap<String,String> expected(Case c,List<Msg> rows,int initial){
        var sorted=new TreeMap<String,String>();
        for(int i=-initial;i<rows.size();i++){
            var m=i<0?make(i):rows.get(i);
            for(int s=0;s<c.shape;s++)sorted.put(m.id+"/"+SensorWrites.TYPE[type(c,m,s)],canonical(c,m,s));
        }
        return sorted;
    }
    static void preload(Connection db,Case c)throws Exception{
        if(c.initial==0)return;
        db.setAutoCommit(false);
        var insert=SensorWrites.prepare(db,sql.resolve("after.sql"));
        try(var ps=insert.statement()){for(int i=-c.initial;i<0;i++){insert.execute(make(i).data);if(i%200==0)db.commit();}db.commit();}
        db.setAutoCommit(true);
    }
    static long[] proc()throws Exception{
        var handle=ProcessHandle.of(pid).orElseThrow();
        long cpu=handle.info().totalCpuDuration().orElseThrow().toMillis();
        var p=new ProcessBuilder(python,"process_stats.py",Long.toString(pid)).redirectErrorStream(true).start();
        var result=new String(p.getInputStream().readAllBytes()).trim();
        if(p.waitFor()!=0)throw new IOException(result);
        var s=result.split("\\s+");
        return new long[]{cpu,Long.parseLong(s[0]),Long.parseLong(s[1]),Long.parseLong(s[2]),Long.parseLong(s[3]),Long.parseLong(s[4]),Long.parseLong(s[5])};
    }
    static Map<String,Long> counters(Connection db)throws Exception{
        var map=new TreeMap<String,Long>();
        String names="'Innodb_os_log_written','Innodb_log_writes','Innodb_data_fsyncs','Innodb_data_read','Innodb_data_written','Innodb_log_waits','Innodb_row_lock_waits','Innodb_buffer_pool_reads','Innodb_buffer_pool_pages_dirty','Innodb_os_log_fsyncs','Com_insert','Com_commit'";
        try(var st=db.createStatement();var rs=st.executeQuery("SHOW GLOBAL STATUS WHERE Variable_name IN ("+names+")")){
            while(rs.next())map.put(rs.getString(1),rs.getLong(2));
        }
        return map;
    }
    record Sample(int position,int worker,int transaction,long insert,long exists,long commit,long elapsed,long scheduled,int inserts,int checks,int affected){}
    record Worker(List<Sample> samples,long serverInserts,long serverCommits,long completedAt){}
    static Worker work(Case c,List<Msg> rows,int w,CountDownLatch ready,CountDownLatch start,long[] clock)throws Exception{
        boolean waiting=false;
        try(var db=connect()){
            db.setAutoCommit(false);
            long insertsBefore=SensorWrites.counter(db,"Com_insert"), commitsBefore=SensorWrites.counter(db,"Com_commit");
            var insert=SensorWrites.prepare(db,query(c));
            try(var ps=insert.statement();var check=db.prepareStatement("SELECT 1 FROM sensor_reading WHERE device_message_id=? LIMIT 1")){
                var result=new ArrayList<Sample>();
                var pending=new ArrayList<long[]>();
                ready.countDown();waiting=true;start.await();
                int group=0;long completedAt=0;
                for(int pos=w;pos<c.n;pos+=c.workers){
                    long due=clock[0]+TimeUnit.MILLISECONDS.toNanos((long)pos*c.interval);
                    if(c.interval>0){long wait=due-System.nanoTime();if(wait>0)TimeUnit.NANOSECONDS.sleep(wait);}
                    long begun=System.nanoTime(),exists=0,sqlTime=0;int calls=0,affected=0;
                    Msg m=rows.get(pos);boolean found=false;
                    if(c.variant.equals("B0")){
                        check.setString(1,m.id);
                        try(var rs=check.executeQuery()){found=rs.next();}
                        exists=System.nanoTime()-begun;
                    }
                    if(!found){
                        long t=System.nanoTime();
                        var data=new HashMap<>(m.data);
                        int count=c.variant.equals("B0")?c.shape:1;
                        for(int s=0;s<count;s++){
                            if(c.shape==1||c.variant.equals("B0"))bindType(data,type(c,m,s));
                            affected+=insert.execute(data);calls++;
                        }
                        sqlTime=System.nanoTime()-t;
                    }
                    pending.add(new long[]{pos,begun,sqlTime,exists,calls,affected,due});
                    if(pending.size()==c.group()||pos+c.workers>=c.n){
                        long t=System.nanoTime();db.commit();long end=System.nanoTime();completedAt=end;
                        for(int i=0;i<pending.size();i++){
                            var a=pending.get(i);
                            result.add(new Sample((int)a[0],w,group,a[2],a[3],i==pending.size()-1?end-t:-1,end-a[1],c.interval>0?end-a[6]:-1,(int)a[4],c.variant.equals("B0")?1:0,(int)a[5]));
                        }
                        pending.clear();group++;
                    }
                }
                return new Worker(result,SensorWrites.counter(db,"Com_insert")-insertsBefore,SensorWrites.counter(db,"Com_commit")-commitsBefore,completedAt);
            }
        }finally{if(!waiting)ready.countDown();}
    }
    static PrintWriter zipped(Path p)throws Exception{return new PrintWriter(new BufferedWriter(new OutputStreamWriter(new GZIPOutputStream(Files.newOutputStream(p)),StandardCharsets.UTF_8)));}
    static void profile(Connection db,Case c)throws Exception{
        Path target=OUT.resolve(c.id());Files.createDirectory(target);
        schema(db,c);preload(db,c);
        var rows=input(c);var expected=expected(c,rows,c.initial);
        var e=sha();expected.values().forEach(line->add(e,line));String expectedHash=digest(e);
        String inputTag=c.label+"-"+c.n+"-"+c.shape+"-"+c.dup+".csv.gz";
        Path inputFile=OUT.resolve("inputs").resolve(inputTag);Files.createDirectories(inputFile.getParent());
        var inputHash=sha();
        try(var fp=Files.exists(inputFile)?null:zipped(inputFile)){
            if(fp!=null)fp.println("position|plant|robot|message|type|value|unit|quality|measured|received[|source]");
            for(int i=0;i<rows.size();i++)for(int s=0;s<c.shape;s++){var line=i+"|"+canonical(c,rows.get(i),s);add(inputHash,line);if(fp!=null)fp.println(line);}
        }
        Map<String,Long> g0;long[] os0,os1;
        var result=new ArrayList<Sample>();
        long serverInserts=0,serverCommits=0,elapsed;
        var pool=Executors.newFixedThreadPool(c.workers);
        long[] clock={0};
        var ready=new CountDownLatch(c.workers);var start=new CountDownLatch(1);
        try{
            var tasks=new ArrayList<Future<Worker>>();
            for(int w=0;w<c.workers;w++){final int worker=w;tasks.add(pool.submit(()->work(c,rows,worker,ready,start,clock)));}
            if(!ready.await(40,TimeUnit.SECONDS))throw new TimeoutException("worker setup");
            g0=counters(db);
            os0=proc();clock[0]=System.nanoTime();start.countDown();
            long lastCommit=0;
            for(var task:tasks){Worker out=task.get(c.n>=10000?420:180,TimeUnit.SECONDS);result.addAll(out.samples);serverInserts+=out.serverInserts;serverCommits+=out.serverCommits;lastCommit=Math.max(lastCommit,out.completedAt);}
            elapsed=lastCommit-clock[0];os1=proc();
        }finally{start.countDown();pool.shutdownNow();}
        var g1=counters(db);
        result.sort(Comparator.comparingInt(Sample::position));
        try(var fp=zipped(target.resolve("requests.csv.gz"))){
            fp.println("position,worker,transaction,insert_ns,exists_ns,commit_ns,handler_to_ack_ns,scheduled_to_ack_ns,insert_calls,exists_calls,affected_rows");
            for(var x:result)fp.printf("%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d%n",x.position,x.worker,x.transaction,x.insert,x.exists,x.commit,x.elapsed,x.scheduled,x.inserts,x.checks,x.affected);
        }
        int actual=0;var h=sha();
        try(var st=db.createStatement();var rs=st.executeQuery("SELECT "+COLS+(c.shape==1?",source_device_id":"")+" FROM sensor_reading ORDER BY device_message_id,sensor_type")){
            while(rs.next()){var fields=new ArrayList<String>();for(int j=1;j<=(c.shape==1?10:9);j++)fields.add(rs.getString(j));add(h,String.join("|",fields));actual++;}
        }
        String observed=digest(h);
        try(var fp=Files.newBufferedWriter(target.resolve("run.properties"))){
            Map<String,Object> meta=new TreeMap<>();
            meta.put("input_sha256",digest(inputHash));meta.put("input_file","inputs/"+inputTag);meta.put("expected_sha256",expectedHash);meta.put("observed_sha256",observed);
            meta.put("expected_rows",expected.size());meta.put("stored_rows",actual);meta.put("elapsed_ns",elapsed);
            meta.put("server_session_insert",serverInserts);meta.put("server_session_commit",serverCommits);
            String[] keys={"cpu_ms","read_bytes","write_bytes","read_ops","write_ops","rss_bytes","host_ram_bytes"};
            for(int i=0;i<keys.length;i++){meta.put(keys[i]+"_before",os0[i]);meta.put(keys[i]+"_after",os1[i]);}
            for(String key:g0.keySet()){meta.put(key+"_before",g0.get(key));meta.put(key+"_after",g1.get(key));}
            for(var entry:meta.entrySet())fp.write(entry.getKey()+"="+entry.getValue()+"\n");
        }
        if(actual!=expected.size()||!expectedHash.equals(observed)||result.size()!=c.n||serverInserts!=result.stream().mapToLong(Sample::inserts).sum()||serverCommits!=result.stream().filter(x->x.commit>=0).count()||actual!=c.initial*c.shape+result.stream().mapToLong(Sample::affected).sum())throw new AssertionError("row hash/count or executed SQL mismatch");
        if(c.label.equals("history")){
            try(var st=db.createStatement();var rs=st.executeQuery("EXPLAIN FORMAT=JSON "+READ)){rs.next();Files.writeString(target.resolve("read-plan.json"),rs.getString(1));}
            try(var st=db.createStatement();var rs=st.executeQuery(READ);var fp=Files.newBufferedWriter(target.resolve("read-result.csv"))){while(rs.next())fp.write(rs.getString(1)+","+rs.getString(2)+"\n");}
        }
        Files.writeString(target.resolve("pass"),"verified\n");System.out.println(c.id()+" PASS");
    }
    static void regression(Connection db,int shape)throws Exception{
        var c=new Case("rollback-replay",23,shape,1,0,0,0,"B2x20",1,false);
        schema(db,c);
        var messages=input(c);
        // Simulate losing a connection before ACK, then replay after a successful COMMIT.
        try(var lost=connect()){
            lost.setAutoCommit(false);
            var insert=SensorWrites.prepare(lost,query(c));
            try(var st=insert.statement()){
                for(var m:messages.subList(0,20)){
                    var d=new HashMap<>(m.data);if(shape==1)bindType(d,type(c,m,0));insert.execute(d);
                }
            }
        }
        try(var st=db.createStatement();var rows=st.executeQuery("SELECT COUNT(*) FROM sensor_reading")){
            rows.next();if(rows.getInt(1)!=0)throw new AssertionError("uncommitted rows visible");
        }
        int[] affected={0,0};
        db.setAutoCommit(false);
        var insert=SensorWrites.prepare(db,query(c));
        try(var st=insert.statement()){
            for(int replay=0;replay<=1;replay++){
                for(int i=0;i<messages.size();i++){
                    var m=messages.get(i);var d=new HashMap<>(m.data);
                    if(shape==1)bindType(d,type(c,m,0));affected[replay]+=insert.execute(d);
                    if((i+1)%20==0 || i+1==messages.size())db.commit();
                }
            }
        }
        db.setAutoCommit(true);
        if(affected[0]!=23*shape||affected[1]!=0)throw new AssertionError("replay incorrectly applied");
        Files.writeString(OUT.resolve("rollback-replay-"+shape+".csv"),"messages,batch,uncommitted_visible,first_affected,replay_affected\n23,20,0,"+affected[0]+",0\n");
    }
    public static void main(String[] args)throws Exception{
        sql=Path.of(args[0]);single=Path.of(args[1]);python=args[2];
        try(var db=connect()){
            regression(db,4);regression(db,1);
            var lines=Files.readAllLines(OUT.resolve("matrix.csv"));
            for(String line:lines.subList(1,lines.size())){
                var c=Case.parse(line);
                try{profile(db,c);}catch(Throwable ex){Files.writeString(OUT.resolve("failure.txt"),c.id()+"\n"+ex.toString());throw ex;}
            }
        }
    }
}
