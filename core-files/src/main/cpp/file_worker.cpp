// Owned, pipe-only file worker. No Binder, ART, network listener or shell commands.
#include <algorithm>
#include <atomic>
#include <cerrno>
#include <condition_variable>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <dirent.h>
#include <fcntl.h>
#include <limits.h>
#include <map>
#include <memory>
#include <mutex>
#include <signal.h>
#include <stdexcept>
#include <string>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <sys/types.h>
#include <sys/uio.h>
#include <sys/xattr.h>
#include <thread>
#include <unistd.h>
#include <vector>
#include <utility>
#include <new>

namespace {
constexpr uint32_t VERSION=3, BEGIN_WITH=0x10000, BEGIN_REJECTED=0x10001, LIST_BYTES=64*1024, CHUNK=1024*1024, MAX_FRAME=CHUNK+64, TRANSFER_BUDGET=8*1024*1024, COPY_BYTES=8*1024*1024;
enum Op { HELLO=1, STAT, ACCESS, LIST_OPEN, LIST_NEXT, CLOSE, OPEN, READ, WRITE,
          SEEK, AVAILABLE, SYNC, MKDIR, CREATE, RENAME, REMOVE, CHMOD, MTIME,
          SPACE, REALPATH, END, CANCEL, BEGIN, COPY };
struct Failure { int code; std::string text; };
[[noreturn]] void fail(const char* text) { throw Failure{errno ? errno : EIO, text}; }
// Frames are filled by read_all/read before publication. Avoid zeroing a full MiB
// that the immediately following syscall overwrites; scalar/header appends still initialize.
template<class T> struct FrameAllocator : std::allocator<T> {
    using value_type=T;
    template<class U> struct rebind { using other=FrameAllocator<U>; };
    FrameAllocator() noexcept=default;
    template<class U> FrameAllocator(const FrameAllocator<U>&) noexcept {}
    template<class U> void construct(U* p){::new(static_cast<void*>(p)) U;}
    template<class U,class A,class... Args> void construct(U* p,A&& a,Args&&... args){
        ::new(static_cast<void*>(p)) U(std::forward<A>(a),std::forward<Args>(args)...);
    }
};
struct Bytes {
    std::vector<uint8_t,FrameAllocator<uint8_t>> data; size_t at=0;
    uint32_t u32() { if(data.size()-at<4)throw Failure{EPROTO,"short frame"}; uint32_t v=0; for(int i=0;i<4;i++)v=(v<<8)|data[at++];return v; }
    uint64_t u64() { uint64_t hi=u32();return (hi<<32)|u32(); }
    std::string str() { uint32_t n=u32();if(n>4096||data.size()-at<n)throw Failure{EINVAL,"invalid path"};std::string s(reinterpret_cast<char*>(data.data()+at),n);at+=n;if(s.find('\0')!=std::string::npos)throw Failure{EINVAL,"NUL in path"};return s; }
    void put32(uint32_t v) { for(int i=3;i>=0;i--)data.push_back(static_cast<uint8_t>(v>>(i*8))); }
    void put64(uint64_t v) { put32(static_cast<uint32_t>(v>>32));put32(static_cast<uint32_t>(v)); }
    void putstr(const std::string& s) { put32(s.size());data.insert(data.end(),s.begin(),s.end()); }
    void done() { if(at!=data.size())throw Failure{EPROTO,"trailing request data"}; }
};
bool read_all(int fd,void* value,size_t size) { auto p=static_cast<uint8_t*>(value);while(size){ssize_t n=::read(fd,p,size);if(n<0&&errno==EINTR)continue;if(n<=0)return false;p+=n;size-=n;}return true; }
std::mutex output_mutex;
void reply(uint64_t id,int code,Bytes payload={}) {
    uint8_t header[16];uint32_t size=12+payload.data.size();
    for(int i=0;i<4;i++){header[i]=size>>(24-i*8);header[12+i]=static_cast<uint32_t>(code)>>(24-i*8);}
    for(int i=0;i<8;i++)header[4+i]=id>>(56-i*8);
    iovec parts[2]={{header,sizeof(header)},{payload.data.data(),payload.data.size()}};
    int first=0;std::lock_guard<std::mutex> lock(output_mutex);
    while(first<2){
        if(parts[first].iov_len==0){first++;continue;}
        ssize_t n=writev(STDOUT_FILENO,parts+first,2-first);
        if(n<0&&errno==EINTR)continue;
        if(n<=0)throw Failure{EPIPE,"reply pipe closed"};
        size_t count=n;
        while(first<2&&count>=parts[first].iov_len){count-=parts[first].iov_len;first++;}
        if(first<2){parts[first].iov_base=static_cast<uint8_t*>(parts[first].iov_base)+count;parts[first].iov_len-=count;}
    }
}
std::atomic<uint32_t> transfer_bytes{0};
struct Reservation {
    uint32_t bytes;
    explicit Reservation(uint32_t n):bytes(n){}
    ~Reservation(){transfer_bytes.fetch_sub(bytes);}
};
std::unique_ptr<Reservation> reserve(uint32_t bytes){
    uint32_t used=transfer_bytes.load();
    do{if(bytes>TRANSFER_BUDGET-used)return nullptr;}while(!transfer_bytes.compare_exchange_weak(used,used+bytes));
    return std::make_unique<Reservation>(bytes);
}
uint32_t reply_budget(uint32_t op){return op==READ?CHUNK+4:(op==LIST_NEXT||op==LIST_OPEN)?2*LIST_BYTES:16384;}
bool drain(uint32_t count){uint8_t buffer[4096];while(count){size_t n=std::min<uint32_t>(count,sizeof(buffer));if(!read_all(0,buffer,n))return false;count-=n;}return true;}
struct Handle {
    int fd=-1;DIR* dir=nullptr;std::string next_name;
    ~Handle(){if(dir)closedir(dir);else if(fd>=0)::close(fd);}
};
struct Owner {
    std::atomic<bool> cancelled{false}; bool ending=false; uint64_t next=1;
    std::map<uint64_t,std::unique_ptr<Handle>> handles;
    uint64_t add(std::unique_ptr<Handle> value){if(handles.size()>=64)throw Failure{EMFILE,"file handle budget"};uint64_t id=next++;handles.emplace(id,std::move(value));return id;}
    Handle& get(uint64_t id){auto i=handles.find(id);if(i==handles.end())throw Failure{EBADF,"closed or foreign handle"};return *i->second;}
    void check(){if(cancelled.load())throw Failure{ECANCELED,"execution cancelled"};}
};
std::mutex owners_mutex;
std::map<uint64_t,std::shared_ptr<Owner>> owners;
struct Task { uint64_t id,owner_id;uint32_t op;std::unique_ptr<Reservation> charge;Bytes body;std::shared_ptr<Owner> owner; };
struct Lane { std::mutex mutex;std::condition_variable changed;std::deque<Task> tasks;bool stopped=false; };
Lane lanes[2];

bool private_path(const std::string& p){return p.rfind("/data/user/",0)==0||p.rfind("/data/user_de/",0)==0||p.rfind("/data/data/",0)==0;}
// Applies only to newly created objects; never relabels an existing user's file.
struct Creation {
    uid_t uid=0;gid_t gid=0;bool preserve=false, app_private=false;int attr=-1;std::string old_label;
    explicit Creation(const std::string& path){
        if(geteuid()!=0)return;
        std::string parent=path.substr(0,path.find_last_of('/'));
        char resolved[PATH_MAX];
        if(realpath(parent.c_str(),resolved))parent=resolved;
        app_private=private_path(parent+"/");
        if(!app_private&&parent.rfind("/data/media/",0)!=0)return;
        struct stat st{};
        if(stat(parent.c_str(),&st)<0)fail("creation parent");
        uid=st.st_uid;gid=st.st_gid;preserve=true;
#ifdef __ANDROID__
        char label[512];ssize_t n=getxattr(parent.c_str(),"security.selinux",label,sizeof(label));if(n<=0)fail("parent security label");
        attr=::open("/proc/thread-self/attr/fscreate",O_RDWR|O_CLOEXEC);if(attr<0)fail("creation security context");
        char old[512];ssize_t count=::read(attr,old,sizeof(old));
        if(count<0){int e=errno;::close(attr);attr=-1;throw Failure{e,"read creation context"};}
        if(count>0)old_label.assign(old,count);
        if(::write(attr,label,strnlen(label,n))<0){int e=errno;::close(attr);attr=-1;throw Failure{e,"cannot preserve creation label"};}
#endif
    }
    void finish(int fd){if(preserve&&fchown(fd,uid,gid)<0)fail("new file owner");}
    ~Creation(){if(attr>=0){const char* text=old_label.empty()?"\n":old_label.data();size_t n=old_label.empty()?1:old_label.size();if(::write(attr,text,n)<0){std::fputs("hukori-files: cannot restore creation context\n",stderr);_exit(74);}::close(attr);}}
};
int open_file(const std::string& path,uint32_t mode,bool exclusive=false) {
    if(mode>2)throw Failure{EINVAL,"invalid open mode"};
    int base=O_CLOEXEC|O_NONBLOCK|(mode==0?O_RDONLY:O_WRONLY)|(mode==2?O_APPEND:0);
    int fd=-1;
    if(mode==0){fd=::open(path.c_str(),base);}
    else {
        // Existing files keep ownership, mode and label. Exclusive creation distinguishes new files.
        if(!exclusive)fd=::open(path.c_str(),base);
        if(fd<0&&(exclusive||errno==ENOENT)){
            Creation identity(path);fd=::open(path.c_str(),base|O_CREAT|O_EXCL,identity.app_private?0600:0666);
            if(fd>=0){try{identity.finish(fd);}catch(...){::close(fd);throw;}}
            else if(!exclusive&&errno==EEXIST)fd=::open(path.c_str(),base);
        }
    }
    if(fd<0)fail("open");
    struct stat st{};
    if(fstat(fd,&st)<0){int e=errno;::close(fd);throw Failure{e,"file status"};}
    if(!S_ISREG(st.st_mode)){::close(fd);throw Failure{S_ISDIR(st.st_mode)?EISDIR:ENOTSUP,"only regular file streams are supported"};}
    if(mode==1&&!exclusive&&ftruncate(fd,0)<0){int e=errno;::close(fd);throw Failure{e,"truncate"};}
    return fd;
}
std::string canonical(std::string path){
    char out[PATH_MAX];if(realpath(path.c_str(),out))return out;
    if(errno!=ENOENT)fail("canonical path");
    auto slash=path.find_last_of('/');if(slash==std::string::npos)return canonical(".")+"/"+path;
    if(slash==path.size()-1)return canonical(path.substr(0,slash));
    std::string name=path.substr(slash+1);std::string base=canonical(slash==0?"/":path.substr(0,slash));
    if(name==".")return base;
    if(name==".."){auto p=base.find_last_of('/');return p==0?"/":base.substr(0,p);}
    return base+(base=="/"?"":"/")+name;
}
// A fallback buffer is retained by its lane, charged to the same transfer budget, and
// released with the lane. It is never shared with another in-flight copy or reply.
struct CopyScratch {
    std::unique_ptr<Reservation> charge;std::unique_ptr<uint8_t[]> bytes;
    uint8_t* get() {
        if(!bytes){auto reserved=reserve(CHUNK);if(!reserved)throw Failure{ENOBUFS,"copy scratch budget"};
            auto allocated=std::unique_ptr<uint8_t[]>(new uint8_t[CHUNK]);charge=std::move(reserved);bytes=std::move(allocated);}
        return bytes.get();
    }
};
std::string next_name(Handle& h) {
    if(!h.next_name.empty()){std::string value=std::move(h.next_name);h.next_name.clear();return value;}
    for(;;){errno=0;auto entry=readdir(h.dir);if(!entry){if(errno)fail("readdir");return {};}
        if(strcmp(entry->d_name,".")&&strcmp(entry->d_name,".."))return entry->d_name;}
}
Bytes list_page(Owner& owner,uint64_t id) {
    auto& h=owner.get(id);if(!h.dir)throw Failure{ENOTDIR,"not a directory handle"};
    Bytes out;out.data.reserve(4096);out.put64(id);out.put32(0);out.put32(0);uint32_t count=0;bool eof=false;
    while(count<128){owner.check();std::string name=next_name(h);if(name.empty()){eof=true;break;}
        if(name.size()>4096)throw Failure{ENAMETOOLONG,"directory entry"};
        size_t required=out.data.size()+4+name.size();
        if(required>LIST_BYTES){h.next_name=std::move(name);break;}
        if(required>out.data.capacity())out.data.reserve(std::min<size_t>(LIST_BYTES,std::max(required,out.data.capacity()*2)));
        out.putstr(name);count++;
    }
    if(count==128){owner.check();h.next_name=next_name(h);eof=h.next_name.empty();}
    for(int i=0;i<4;i++)out.data[8+i]=count>>(24-i*8);
    if(eof){owner.handles.erase(id);std::fill(out.data.begin(),out.data.begin()+8,0);out.data[15]=1;}
    return out;
}
Bytes execute(Task& t,CopyScratch& scratch){
    auto& o=*t.owner;auto& b=t.body;Bytes out;
    if(t.op==END){b.done();o.handles.clear();return out;}
    o.check();
    switch(t.op){
    case STAT:{std::string p=b.str();b.done();struct stat s{};if(stat(p.c_str(),&s)<0)fail("stat");out.put32(s.st_mode);out.put64(s.st_size);out.put64(static_cast<uint64_t>(s.st_mtim.tv_sec)*1000+s.st_mtim.tv_nsec/1000000);break;}
    case ACCESS:{std::string p=b.str();uint32_t mode=b.u32();b.done();if(mode>7)throw Failure{EINVAL,"access mode"};out.put32(access(p.c_str(),mode)==0);break;}
    case LIST_OPEN:{std::string p=b.str();b.done();auto h=std::make_unique<Handle>();h->dir=opendir(p.c_str());if(!h->dir)fail("opendir");
        uint64_t id=o.add(std::move(h));try{out=list_page(o,id);}catch(...){o.handles.erase(id);throw;}break;}
    case LIST_NEXT:{uint64_t id=b.u64();b.done();out=list_page(o,id);break;}
    case CLOSE:{auto id=b.u64();b.done();auto& h=o.get(id);int fd=h.fd;if(!h.dir&&fd>=0){h.fd=-1;if(::close(fd)<0){o.handles.erase(id);fail("close");}}o.handles.erase(id);break;}
    case OPEN:{std::string p=b.str();uint32_t mode=b.u32();b.done();if(o.handles.size()>=64)throw Failure{EMFILE,"file handle budget"};auto h=std::make_unique<Handle>();h->fd=open_file(p,mode);out.put64(o.add(std::move(h)));break;}
    case READ:{auto& h=o.get(b.u64());uint32_t n=b.u32();b.done();if(h.fd<0||n>CHUNK)throw Failure{EINVAL,"read size or handle"};
        out.data.resize(n+4);ssize_t got;do{got=::read(h.fd,out.data.data()+4,n);}while(got<0&&errno==EINTR&&!o.cancelled.load());
        if(got<0)fail("read");
        uint32_t count=got==0&&n!=0?UINT32_MAX:static_cast<uint32_t>(got);
        for(int i=0;i<4;i++)out.data[i]=count>>(24-i*8);
        out.data.resize(4+got);break;}
    case COPY:{uint64_t source_id=b.u64();auto& source=o.get(source_id);auto& target=o.get(b.u64());uint32_t limit=b.u32();b.done();
        if(source.fd<0||target.fd<0||limit>COPY_BYTES)throw Failure{EINVAL,"copy size or handle"};
        struct stat from{},to{};if(fstat(source.fd,&from)<0||fstat(target.fd,&to)<0)fail("copy status");
        if(from.st_dev==to.st_dev&&from.st_ino==to.st_ino)throw Failure{EINVAL,"cannot copy a file onto itself"};
        uint32_t total=0;
        while(total<limit){o.check();
            uint8_t* buffer=scratch.get();ssize_t got=::read(source.fd,buffer,std::min(CHUNK,limit-total));
            if(got<0&&errno==EINTR)continue;
            if(got<0)fail("copy read (possibly partial)");
            if(got==0)break;
            size_t at=0;while(at<static_cast<size_t>(got)){o.check();ssize_t put=::write(target.fd,buffer+at,got-at);
                if(put<0&&errno==EINTR)continue;
                if(put<=0)fail("copy write (possibly partial)");
                at+=put;
            }total+=got;
        }out.put64(total);break;}
    case WRITE:{auto& h=o.get(b.u64());uint32_t n=b.u32();if(h.fd<0||n>CHUNK||b.data.size()-b.at!=n)throw Failure{EINVAL,"write size or handle"};size_t at=0;while(at<n){o.check();ssize_t put=::write(h.fd,b.data.data()+b.at+at,n-at);if(put<0&&errno==EINTR)continue;if(put<=0)fail("write (possibly partial)");at+=put;}out.put32(at);break;}
    case SEEK:{auto& h=o.get(b.u64());int64_t delta=static_cast<int64_t>(b.u64());b.done();off_t pos=lseek(h.fd,delta,SEEK_CUR);if(pos<0)fail("seek");out.put64(pos);break;}
    case AVAILABLE:{auto& h=o.get(b.u64());b.done();struct stat s{};if(fstat(h.fd,&s)<0)fail("fstat");off_t pos=lseek(h.fd,0,SEEK_CUR);if(pos<0)fail("position");out.put64(std::max<int64_t>(0,s.st_size-pos));break;}
    case SYNC:{auto& h=o.get(b.u64());b.done();if(fsync(h.fd)<0)fail("fsync");break;}
    case MKDIR:{std::string p=b.str();b.done();Creation identity(p);if(mkdir(p.c_str(),identity.app_private?0700:0777)<0)fail("mkdir");int fd=::open(p.c_str(),O_RDONLY|O_DIRECTORY|O_CLOEXEC|O_NOFOLLOW);if(fd<0)fail("new directory metadata (directory was created)");try{identity.finish(fd);}catch(...){::close(fd);throw;}::close(fd);break;}
    case CREATE:{std::string p=b.str();b.done();int fd=open_file(p,1,true);if(::close(fd)<0)fail("close new file");break;}
    case RENAME:{std::string from=b.str(),to=b.str();b.done();if(rename(from.c_str(),to.c_str())<0)fail("rename");break;}
    case REMOVE:{std::string p=b.str();b.done();if(remove(p.c_str())<0)fail("delete");break;}
    case CHMOD:{std::string p=b.str();uint32_t bits=b.u32(),set=b.u32();b.done();if(bits>0777||set>1)throw Failure{EINVAL,"mode"};struct stat s{};if(stat(p.c_str(),&s)<0)fail("stat chmod");mode_t mode=set?(s.st_mode|bits):(s.st_mode&~bits);if(chmod(p.c_str(),mode&07777)<0)fail("chmod");break;}
    case MTIME:{std::string p=b.str();int64_t ms=static_cast<int64_t>(b.u64());b.done();if(ms<0)throw Failure{EINVAL,"negative timestamp"};timespec times[2]{};times[0].tv_nsec=UTIME_OMIT;times[1].tv_sec=ms/1000;times[1].tv_nsec=(ms%1000)*1000000;if(utimensat(AT_FDCWD,p.c_str(),times,0)<0)fail("utimensat");break;}
    case SPACE:{std::string p=b.str();b.done();struct statvfs s{};if(statvfs(p.c_str(),&s)<0)fail("statvfs");out.put64(static_cast<uint64_t>(s.f_blocks)*s.f_frsize);out.put64(static_cast<uint64_t>(s.f_bfree)*s.f_frsize);out.put64(static_cast<uint64_t>(s.f_bavail)*s.f_frsize);break;}
    case REALPATH:{std::string p=b.str();b.done();out.putstr(canonical(p));break;}
    default:throw Failure{ENOTSUP,"unsupported file operation"};
    }
    return out;
}
void run_lane(Lane& lane){
    CopyScratch scratch;
    for(;;){Task task;{
        std::unique_lock<std::mutex> lock(lane.mutex);lane.changed.wait(lock,[&]{return lane.stopped||!lane.tasks.empty();});
        if(lane.tasks.empty())return;
        task=std::move(lane.tasks.front());lane.tasks.pop_front();
    }
    try{auto result=execute(task,scratch);reply(task.id,0,std::move(result));}
    catch(const Failure& e){try{Bytes detail;detail.putstr(e.text);reply(task.id,e.code,std::move(detail));}catch(...) {}}
    catch(...){try{Bytes detail;detail.putstr("worker operation failure");reply(task.id,EIO,std::move(detail));}catch(...) {}}
    if(task.op==END){
        task.owner->handles.clear();std::lock_guard<std::mutex> lock(owners_mutex);owners.erase(task.owner_id);
    }
    }
}
}

#include "file_watch.h"

int main(int argc,char** argv){
    if(argc==2 && !strcmp(argv[1],"--watch")){signal(SIGPIPE,SIG_IGN);return hukori_watch::run();}
    signal(SIGPIPE,SIG_IGN);umask(0022);
    std::thread a(run_lane,std::ref(lanes[0])),b(run_lane,std::ref(lanes[1]));
    try{
        for(;;){
            uint8_t prefix[4];if(!read_all(0,prefix,sizeof(prefix)))break;
            uint32_t n=(uint32_t(prefix[0])<<24)|(uint32_t(prefix[1])<<16)|(uint32_t(prefix[2])<<8)|prefix[3];if(n<20||n>MAX_FRAME)throw Failure{EPROTO,"request frame size"};
            // Admission needs only the fixed header. Keep it on the stack so the
            // charged body is allocated once, after its size and budget are known.
            uint8_t header[20];if(!read_all(0,header,sizeof(header)))break;
            uint64_t id=0,owner_id=0;uint32_t wire_op=0;
            for(int i=0;i<8;i++){id=(id<<8)|header[i];owner_id=(owner_id<<8)|header[8+i];}
            for(int i=0;i<4;i++)wire_op=(wire_op<<8)|header[16+i];
            uint32_t op=wire_op&~BEGIN_WITH;
            bool with_begin=(wire_op&BEGIN_WITH)!=0;
            bool control=op==HELLO||op==BEGIN||op==CANCEL||op==END;
            if(control&&(n>24||with_begin))throw Failure{EPROTO,"control frame size or combined admission"};
            if(op<HELLO||op>COPY)throw Failure{EPROTO,"unknown operation"};
            auto charge=reserve(control?0:n+reply_budget(op));
            if(!charge){
                if(!drain(n-20))break;
                int rejected=ENOBUFS;
                if(with_begin) {
                    // Combined admission has the same lifetime as a successful separate
                    // BEGIN even if the operation itself exceeds the transfer budget.
                    std::lock_guard<std::mutex> lock(owners_mutex);
                    if(owner_id==0||owners.count(owner_id)||owners.size()>=64)rejected=BEGIN_REJECTED;
                    else owners.emplace(owner_id,std::make_shared<Owner>());
                }
                reply(id,rejected);continue;
            }
            Bytes body;body.data.resize(n);std::copy_n(header,sizeof(header),body.data.begin());body.at=sizeof(header);
            if(!read_all(0,body.data.data()+sizeof(header),n-sizeof(header)))break;
            if(op==HELLO){uint32_t version=body.u32();body.done();if(version!=VERSION)throw Failure{EPROTO,"protocol version"};Bytes result;result.put32(VERSION);result.put32(geteuid());result.put64(getpid());reply(id,0,std::move(result));continue;}
            std::shared_ptr<Owner> owner;
            int begin_error=0;
            {
                std::lock_guard<std::mutex> lock(owners_mutex);
                auto i=owners.find(owner_id);if(i!=owners.end())owner=i->second;
                if(op==BEGIN||with_begin){
                    if(op==BEGIN)body.done();
                    if(owner_id==0||owner||owners.size()>=64)begin_error=with_begin?BEGIN_REJECTED:EBUSY;
                    else {owner=std::make_shared<Owner>();owners.emplace(owner_id,owner);}
                }
            }
            // Pipe output is never performed under owner/lane management locks.
            if(op==BEGIN||begin_error){reply(id,begin_error);continue;}
            if(!owner){reply(id,EBADF);continue;}
            if(op==CANCEL||op==END){
                body.done();
                if(owner->ending){reply(id,EALREADY);continue;}
                owner->ending=true;owner->cancelled=true;op=END;
            }else if(owner->cancelled.load()){reply(id,ECANCELED);continue;}
            auto& lane=lanes[owner_id%2];
            bool accepted;
            std::deque<Task> cancelled;
            {
                std::lock_guard<std::mutex> lock(lane.mutex);
                if(op==END){
                    for(auto it=lane.tasks.begin();it!=lane.tasks.end();){
                        if(it->owner_id==owner_id){cancelled.push_back(std::move(*it));it=lane.tasks.erase(it);}else ++it;
                    }
                }
                // At most 64 owners can enqueue one cleanup each, beyond 32 ordinary requests.
                accepted=op==END||lane.tasks.size()<32;
                if(accepted)lane.tasks.push_back(Task{id,owner_id,op,std::move(charge),std::move(body),owner});
            }
            for(auto& task:cancelled)reply(task.id,ECANCELED);
            if(accepted)lane.changed.notify_one();else reply(id,EBUSY);
        }
    }catch(const Failure& e){std::fprintf(stderr,"hukori-files: %s (%d)\n",e.text.c_str(),e.code);}
    catch(...){std::fputs("hukori-files: startup/transport failure\n",stderr);}
    {std::lock_guard<std::mutex> lock(owners_mutex);for(auto& owner:owners)owner.second->cancelled=true;}
    for(auto& lane:lanes){{std::lock_guard<std::mutex> lock(lane.mutex);lane.stopped=true;}lane.changed.notify_one();}
    // A dead peer cannot leave a privileged child resident behind stuck filesystem IO.
    // This is a one-shot shutdown deadline, never a status polling loop.
    std::mutex exit_mutex;std::condition_variable exited;bool done=false;
    std::thread deadline([&]{std::unique_lock<std::mutex> lock(exit_mutex);
        if(!exited.wait_for(lock,std::chrono::seconds(3),[&]{return done;}))_exit(75);});
    a.join();b.join();owners.clear();
    {std::lock_guard<std::mutex> lock(exit_mutex);done=true;}exited.notify_one();deadline.join();return 0;
}
