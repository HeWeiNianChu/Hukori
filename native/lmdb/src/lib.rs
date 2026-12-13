use std::{collections::HashMap, ffi::{c_char,c_int,c_uint,c_void}, ptr, sync::{Arc,Mutex,OnceLock}, sync::atomic::{AtomicU64,AtomicU32,Ordering}};
#[repr(C)] struct Val { size:usize, data:*mut c_void }
unsafe extern "C" {
    fn mdb_env_create(env:*mut *mut c_void)->c_int;
    fn mdb_env_set_mapsize(env:*mut c_void,size:usize)->c_int;
    fn mdb_env_open(env:*mut c_void,path:*const c_char,flags:c_uint,mode:c_uint)->c_int;
    fn mdb_env_close(env:*mut c_void);
    fn mdb_txn_begin(env:*mut c_void,parent:*mut c_void,flags:c_uint,txn:*mut *mut c_void)->c_int;
    fn mdb_txn_commit(txn:*mut c_void)->c_int;
    fn mdb_txn_abort(txn:*mut c_void);
    fn mdb_dbi_open(txn:*mut c_void,name:*const c_char,flags:c_uint,dbi:*mut c_uint)->c_int;
    fn mdb_get(txn:*mut c_void,db:c_uint,key:*mut Val,value:*mut Val)->c_int;
    fn mdb_put(txn:*mut c_void,db:c_uint,key:*mut Val,value:*mut Val,flags:c_uint)->c_int;
    fn mdb_del(txn:*mut c_void,db:c_uint,key:*mut Val,value:*mut Val)->c_int;
    fn mdb_cursor_open(txn:*mut c_void,db:c_uint,cursor:*mut *mut c_void)->c_int;
    fn mdb_cursor_close(cursor:*mut c_void);
    fn mdb_cursor_get(cursor:*mut c_void,key:*mut Val,value:*mut Val,op:c_uint)->c_int;
}
const NOT_FOUND:i32=-30798;
struct Env(*mut c_void,AtomicU32);unsafe impl Send for Env {} unsafe impl Sync for Env {}
impl Drop for Env { fn drop(&mut self){unsafe{mdb_env_close(self.0)}} }
struct Tx { raw:*mut c_void, db:u32, _env:Arc<Env>, write:bool }
unsafe impl Send for Tx {}
impl Drop for Tx { fn drop(&mut self){if !self.raw.is_null(){unsafe{mdb_txn_abort(self.raw)}}} }
static NEXT:AtomicU64=AtomicU64::new(1);
static ENVS:OnceLock<Mutex<HashMap<u64,Arc<Env>>>>=OnceLock::new();
static TXS:OnceLock<Mutex<HashMap<u64,Tx>>>=OnceLock::new();
fn envs()->&'static Mutex<HashMap<u64,Arc<Env>>>{ENVS.get_or_init(||Mutex::new(HashMap::new()))}
fn txs()->&'static Mutex<HashMap<u64,Tx>>{TXS.get_or_init(||Mutex::new(HashMap::new()))}
fn guard(f:impl FnOnce()->i64)->i64{std::panic::catch_unwind(std::panic::AssertUnwindSafe(f)).unwrap_or(-1)}
#[no_mangle] pub unsafe extern "C" fn h_open(path:*const c_char)->i64 {guard(||{
    if path.is_null(){return -1} let mut raw=ptr::null_mut();let rc=mdb_env_create(&mut raw);if rc!=0{return rc as i64}
    let env=Arc::new(Env(raw,AtomicU32::new(0))); let rc=mdb_env_set_mapsize(raw,if usize::BITS==64{2*1024*1024*1024}else{512*1024*1024});if rc!=0{return rc as i64}
    // Default durability; no NOSYNC, NOMETASYNC, MAPASYNC or WRITEMAP flags.
    let rc=mdb_env_open(raw,path,0x200000,0o600);if rc!=0{return rc as i64}
    let id=NEXT.fetch_add(1,Ordering::Relaxed);envs().lock().unwrap().insert(id,env);id as i64
})}
#[no_mangle] pub extern "C" fn h_close(id:u64)->i64{guard(||{envs().lock().unwrap().remove(&id);0})}
#[no_mangle] pub unsafe extern "C" fn h_begin(id:u64,write:c_int)->i64{guard(||{
    let env=match envs().lock().unwrap().get(&id){Some(e)=>e.clone(),None=>return -1};
    let mut raw=ptr::null_mut();let rc=mdb_txn_begin(env.0,ptr::null_mut(),if write!=0{0}else{0x20000},&mut raw);if rc!=0{return rc as i64}
    let mut tx=Tx{raw,db:0,_env:env,write:write!=0};let rc=mdb_dbi_open(raw,ptr::null(),0,&mut tx.db);if rc!=0{return rc as i64}
    let id=NEXT.fetch_add(1,Ordering::Relaxed);txs().lock().unwrap().insert(id,tx);id as i64
})}
#[no_mangle] pub unsafe extern "C" fn h_end(id:u64,commit:c_int)->i64{guard(||{
    let mut tx=match txs().lock().unwrap().remove(&id){Some(t)=>t,None=>return -1};
    if commit!=0 && tx.write {let raw=tx.raw;tx.raw=ptr::null_mut();mdb_txn_commit(raw) as i64}else{0}
})}
#[no_mangle] pub unsafe extern "C" fn h_put(id:u64,k:*const u8,kn:usize,v:*const u8,vn:usize,delete:c_int)->i64{guard(||{
    let txs=txs().lock().unwrap();let tx=match txs.get(&id){Some(t) if t.write=>t,_=>return -1};
    let mut key=Val{size:kn,data:k as *mut c_void};let mut val=Val{size:vn,data:v as *mut c_void};
    let rc=if delete!=0{mdb_del(tx.raw,tx.db,&mut key,ptr::null_mut())}else{mdb_put(tx.raw,tx.db,&mut key,&mut val,0)};
    if rc==NOT_FOUND && delete!=0{0}else{rc as i64}
})}
type Sink=unsafe extern "C" fn(*mut c_void,*const u8,usize,*const u8,usize);
#[no_mangle] pub unsafe extern "C" fn h_get(id:u64,k:*const u8,kn:usize,sink:Sink,ctx:*mut c_void)->i64{guard(||{
    let txs=txs().lock().unwrap();let tx=match txs.get(&id){Some(t)=>t,None=>return -1};
    let mut key=Val{size:kn,data:k as *mut c_void};let mut val=Val{size:0,data:ptr::null_mut()};
    let rc=mdb_get(tx.raw,tx.db,&mut key,&mut val);if rc==NOT_FOUND{return 1}if rc!=0{return rc as i64}
    sink(ctx,k,kn,val.data as *const u8,val.size);0
})}
#[no_mangle] pub unsafe extern "C" fn h_scan(id:u64,p:*const u8,pn:usize,a:*const u8,an:usize,limit:usize,sink:Sink,ctx:*mut c_void)->i64{guard(||{
    if limit>10000{return -1} let txs=txs().lock().unwrap();let tx=match txs.get(&id){Some(t)=>t,None=>return -1};
    let prefix=std::slice::from_raw_parts(p,pn);let after=std::slice::from_raw_parts(a,an);
    let start=if after>prefix{after}else{prefix};let mut cur=ptr::null_mut();let rc=mdb_cursor_open(tx.raw,tx.db,&mut cur);if rc!=0{return rc as i64}
    struct Cursor(*mut c_void);impl Drop for Cursor{fn drop(&mut self){unsafe{mdb_cursor_close(self.0)}}}let _cursor=Cursor(cur);
    let mut key=Val{size:start.len(),data:start.as_ptr() as *mut c_void};let mut val=Val{size:0,data:ptr::null_mut()};let mut rc=mdb_cursor_get(cur,&mut key,&mut val,if start.is_empty(){0}else{17});let mut count=0;
    while rc==0 && count<limit {
        let bytes=std::slice::from_raw_parts(key.data as *const u8,key.size);if !bytes.starts_with(prefix){break}
        if bytes>after {sink(ctx,bytes.as_ptr(),bytes.len(),val.data as *const u8,val.size);count+=1}
        rc=mdb_cursor_get(cur,&mut key,&mut val,8);
    }
    if rc==0 || rc==NOT_FOUND{0}else{rc as i64}
})}

// Optimized transactions remain on their creating thread. No global mutex is held for get/scan/put.
use std::cell::RefCell;
thread_local! { static LOCAL_TXS:RefCell<HashMap<u64,Tx>>=RefCell::new(HashMap::new()); }
fn error_code(rc:i32)->i64{if rc>0{-(rc as i64)}else{rc as i64}}
#[no_mangle] pub unsafe extern "C" fn h_fast_begin(id:u64,write:c_int)->i64{guard(||{
    let env=match envs().lock().unwrap().get(&id){Some(e)=>e.clone(),None=>return -1};
    let mut raw=ptr::null_mut();let rc=mdb_txn_begin(env.0,ptr::null_mut(),if write!=0{0}else{0x20000},&mut raw);if rc!=0{return error_code(rc)}
    let tx=Tx{raw,db:env.1.load(Ordering::Relaxed),_env:env,write:write!=0};
    let id=NEXT.fetch_add(1,Ordering::Relaxed);LOCAL_TXS.with(|cell|{cell.borrow_mut().insert(id,tx);});id as i64
})}
#[no_mangle] pub unsafe extern "C" fn h_fast_end(id:u64,commit:c_int)->i64{guard(||LOCAL_TXS.with(|cell|{
    let mut tx=match cell.borrow_mut().remove(&id){Some(t)=>t,None=>return -1};
    if commit!=0&&tx.write{let raw=tx.raw;tx.raw=ptr::null_mut();error_code(mdb_txn_commit(raw))}else{0}
}))}
#[no_mangle] pub unsafe extern "C" fn h_fast_get(id:u64,k:*const u8,kn:usize,sink:Sink,ctx:*mut c_void)->i64{guard(||LOCAL_TXS.with(|cell|{
    let txs=cell.borrow();let tx=match txs.get(&id){Some(t)=>t,None=>return -1};
    let mut key=Val{size:kn,data:k as *mut c_void};let mut val=Val{size:0,data:ptr::null_mut()};let rc=mdb_get(tx.raw,tx.db,&mut key,&mut val);
    if rc==NOT_FOUND{return 1}if rc!=0{return error_code(rc)}sink(ctx,k,kn,val.data as *const u8,val.size);0
}))}
#[no_mangle] pub unsafe extern "C" fn h_fast_scan(id:u64,p:*const u8,pn:usize,a:*const u8,an:usize,limit:usize,sink:Sink,ctx:*mut c_void)->i64{guard(||LOCAL_TXS.with(|cell|{
    if limit>10000{return -1}let txs=cell.borrow();let tx=match txs.get(&id){Some(t)=>t,None=>return -1};
    let prefix=std::slice::from_raw_parts(p,pn);let after=std::slice::from_raw_parts(a,an);let start=if after>prefix{after}else{prefix};
    let mut cursor=ptr::null_mut();let rc=mdb_cursor_open(tx.raw,tx.db,&mut cursor);if rc!=0{return error_code(rc)}
    struct Cursor(*mut c_void);impl Drop for Cursor{fn drop(&mut self){unsafe{mdb_cursor_close(self.0)}}}let _cursor=Cursor(cursor);
    let mut key=Val{size:start.len(),data:start.as_ptr() as *mut c_void};let mut val=Val{size:0,data:ptr::null_mut()};let mut rc=mdb_cursor_get(cursor,&mut key,&mut val,if start.is_empty(){0}else{17});let mut count=0;
    while rc==0&&count<limit{let bytes=std::slice::from_raw_parts(key.data as *const u8,key.size);if !bytes.starts_with(prefix){break}
        if bytes>after{sink(ctx,bytes.as_ptr(),bytes.len(),val.data as *const u8,val.size);count+=1}rc=mdb_cursor_get(cursor,&mut key,&mut val,8);
    }if rc==0||rc==NOT_FOUND{0}else{error_code(rc)}
}))}
// Packed batch: big-endian key length, signed value length (-1 delete), then key/value bytes.
#[no_mangle] pub unsafe extern "C" fn h_fast_batch(id:u64,data:*const u8,len:usize)->i64{guard(||LOCAL_TXS.with(|cell|{
    let txs=cell.borrow();let tx=match txs.get(&id){Some(t)if t.write=>t,_=>return -1};let bytes=std::slice::from_raw_parts(data,len);let mut at=0;
    while at<len{
        if len-at<8{return -1}let kn=u32::from_be_bytes(bytes[at..at+4].try_into().unwrap())as usize;
        let vn=i32::from_be_bytes(bytes[at+4..at+8].try_into().unwrap());at+=8;
        if vn< -1||kn==0||kn>len-at{return -1}let key_ptr=bytes[at..].as_ptr();at+=kn;
        let value_len=vn.max(0)as usize;if value_len>len-at{return -1}
        let mut key=Val{size:kn,data:key_ptr as *mut c_void};let mut val=Val{size:value_len,data:bytes[at..].as_ptr() as *mut c_void};at+=value_len;
        let rc=if vn<0{mdb_del(tx.raw,tx.db,&mut key,ptr::null_mut())}else{mdb_put(tx.raw,tx.db,&mut key,&mut val,0)};
        if rc!=0&&!(vn<0&&rc==NOT_FOUND){return error_code(rc)}
    }0
}))}
#[no_mangle] pub unsafe extern "C" fn h_fast_open(path:*const c_char)->i64{guard(||{
    if path.is_null(){return -1}let mut raw=ptr::null_mut();let rc=mdb_env_create(&mut raw);if rc!=0{return error_code(rc)}
    let env=Arc::new(Env(raw,AtomicU32::new(0)));let rc=mdb_env_set_mapsize(raw,if usize::BITS==64{2*1024*1024*1024}else{512*1024*1024});if rc!=0{return error_code(rc)}
    let rc=mdb_env_open(raw,path,0x200000,0o600);if rc!=0{return error_code(rc)}
    let mut initial=ptr::null_mut();let rc=mdb_txn_begin(raw,ptr::null_mut(),0,&mut initial);if rc!=0{return error_code(rc)}
    let mut db=0;let rc=mdb_dbi_open(initial,ptr::null(),0,&mut db);if rc!=0{mdb_txn_abort(initial);return error_code(rc)}
    let rc=mdb_txn_commit(initial);if rc!=0{return error_code(rc)}env.1.store(db,Ordering::Relaxed);
    let id=NEXT.fetch_add(1,Ordering::Relaxed);envs().lock().unwrap().insert(id,env);id as i64
})}

#[cfg(test)] mod tests {
    use super::*;
    use std::{ffi::CString,sync::{Barrier,atomic::AtomicBool},thread};
    unsafe extern "C" fn collect(ctx:*mut c_void,_k:*const u8,_kn:usize,v:*const u8,n:usize){
        *(ctx as *mut Vec<u8>)=std::slice::from_raw_parts(v,n).to_vec();
    }
    fn packed(key:&[u8],value:&[u8])->Vec<u8>{
        let mut bytes=Vec::new();bytes.extend_from_slice(&(key.len()as u32).to_be_bytes());bytes.extend_from_slice(&(value.len()as i32).to_be_bytes());bytes.extend_from_slice(key);bytes.extend_from_slice(value);bytes
    }
    unsafe fn put(tx:u64,n:u64){let bytes=packed(b"value",&n.to_be_bytes());assert_eq!(h_fast_batch(tx,bytes.as_ptr(),bytes.len()),0)}
    unsafe fn get(tx:u64)->u64{let mut value=Vec::<u8>::new();assert_eq!(h_fast_get(tx,b"value".as_ptr(),5,collect,&mut value as *mut _ as *mut c_void),0);u64::from_be_bytes(value.try_into().unwrap())}
    #[test] fn concurrent_snapshots_and_aborted_writer(){unsafe{
        let dir=std::env::temp_dir().join(format!("hukori-lmdb-contract-{}",std::process::id()));std::fs::create_dir_all(&dir).unwrap();
        let path=CString::new(dir.to_str().unwrap()).unwrap();let env=h_fast_open(path.as_ptr());assert!(env>0);let env=env as u64;
        let tx=h_fast_begin(env,1)as u64;put(tx,0);assert_eq!(h_fast_end(tx,1),0);
        let barrier=Arc::new(Barrier::new(9));let done=Arc::new(AtomicBool::new(false));let mut readers=Vec::new();
        for _ in 0..8{let barrier=barrier.clone();let done=done.clone();readers.push(thread::spawn(move||{
            barrier.wait();while !done.load(Ordering::Acquire){let tx=h_fast_begin(env,0);assert!(tx>0);let first=get(tx as u64);thread::yield_now();assert_eq!(first,get(tx as u64));assert_eq!(h_fast_end(tx as u64,0),0);}
        }));}
        barrier.wait();for n in 1..=200{let tx=h_fast_begin(env,1);assert!(tx>0);put(tx as u64,n);assert_eq!(h_fast_end(tx as u64,1),0)}
        done.store(true,Ordering::Release);for reader in readers{reader.join().unwrap()}
        let tx=h_fast_begin(env,1)as u64;put(tx,999);assert_eq!(h_fast_end(tx,0),0);
        let tx=h_fast_begin(env,0)as u64;assert_eq!(get(tx),200);assert_eq!(h_fast_end(tx,0),0);h_close(env);
        let env=h_fast_open(path.as_ptr())as u64;let tx=h_fast_begin(env,0)as u64;assert_eq!(get(tx),200);h_fast_end(tx,0);h_close(env);
        std::fs::remove_dir_all(dir).unwrap();
    }}
}
