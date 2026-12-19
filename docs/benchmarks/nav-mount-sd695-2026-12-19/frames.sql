with mt as (select th.utid from thread th join process p using(upid) where p.name='crow.bench.e1' and th.is_main_thread),
m as (select s.id,s.ts,s.dur,s.name from slice s join thread_track t on s.track_id=t.id where t.utid in (select utid from mt)),
f as (select * from m where name like 'Choreographer#doFrame%' and dur>1e6),
st as (select ts,dur from thread_state where utid in (select utid from mt) and state='Running')
select cast(f.ts/1e6 as int) t, f.dur/1e6 frame,
 ifnull((select sum(dur)/1e6 from m where m.ts>=f.ts and m.ts<f.ts+f.dur and m.name='measure'),0) meas,
 ifnull((select sum(dur)/1e6 from m where m.ts>=f.ts and m.ts<f.ts+f.dur and m.name like 'Record View#draw%'),0) rec,
 (select sum(min(st.ts+st.dur,f.ts+f.dur)-max(st.ts,f.ts))/1e6 from st where st.ts<f.ts+f.dur and st.ts+st.dur>f.ts) run
from f order by f.ts;
