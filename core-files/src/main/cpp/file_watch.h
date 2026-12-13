// Separate pipe protocol/process: a subscription never occupies a file request lane.
#pragma once
#include <sys/inotify.h>
#include <poll.h>
#include <set>

// Bytes may use a translation-unit-local allocator; keep its consumers local too.
namespace {
namespace hukori_watch {
constexpr uint32_t MAGIC=0x48574653, VERSION=1, MAX_CONFIGS=128, MAX_WATCHES=8192, MAX_EVENTS=8192;
constexpr uint32_t MASK=IN_CREATE|IN_MODIFY|IN_ATTRIB|IN_DELETE|IN_MOVED_FROM|IN_MOVED_TO|
    IN_CLOSE_WRITE|IN_OPEN|IN_DELETE_SELF|IN_MOVE_SELF|IN_UNMOUNT;
struct Config {std::string path;bool directory,recursive;};
struct Raw {int wd;std::string name;uint32_t mask,cookie;};
struct Move {std::string path;bool closed,directory,announced=false;};
bool below(const std::string& p,const std::string& root){return p==root||(p.size()>root.size()&&p.compare(0,root.size(),root)==0&&(root=="/"||p[root.size()]=='/'));}
std::string parent(const std::string& p){auto n=p.find_last_of('/');return n==0?"/":p.substr(0,n);}
std::string join(const std::string& p,const char* name){return p=="/"?p+name:p+"/"+name;}
bool contains(const Config& c,const std::string& p){return !p.empty()&&(p==c.path||(c.directory&&(c.recursive?below(p,c.path):parent(p)==c.path)));}
class Watcher {
    int fd=-1;
    std::vector<Config> configs;
    std::map<int,std::string> paths;
    std::map<std::string,int> descriptors;
    std::map<int,std::string> files;
    std::map<std::string,int> fileDescriptors;
    std::set<int> detachedFiles;
    std::set<std::string> closed;
    std::map<uint32_t,Move> moves;
    std::set<int> detached, retired;
    std::deque<decltype(Bytes{}.data)> output;
    size_t outputBytes=0,outputAt=0;
    bool active=false;
    void frame(Bytes b){
        if(outputBytes+b.data.size()+4>1024*1024)throw Failure{ENOBUFS,"file event output overflow; subscription stopped"};
        Bytes packet;packet.put32(b.data.size());packet.data.insert(packet.data.end(),b.data.begin(),b.data.end());
        outputBytes+=packet.data.size();output.push_back(std::move(packet.data));
    }
    void status(uint32_t type,const std::string& message){Bytes b;b.put32(type);b.putstr(message);frame(std::move(b));}
    bool watch(const std::string& path,std::set<std::string>& wanted,bool optionalAncestor=false){
        wanted.insert(path);
        if(descriptors.count(path))return true;
        if(paths.size()+files.size()>=MAX_WATCHES)throw Failure{ENOSPC,"directory watch budget exceeded"};
        int wd=inotify_add_watch(fd,path.c_str(),MASK|IN_ONLYDIR|IN_DONT_FOLLOW);
        if(wd<0){
            if(errno==ENOENT||errno==ENOTDIR)return false;
            if(optionalAncestor&&(errno==EACCES||errno==EPERM))return false;
            fail("cannot watch directory");
        }
        // Canonical roots avoid aliases sharing a descriptor with contradictory path identities.
        if(retired.count(wd)||(paths.count(wd)&&paths.at(wd)!=path))throw Failure{EINVAL,"ambiguous directory watch alias"};
        paths[wd]=path;descriptors[path]=wd;return true;
    }
    bool relevantFile(const std::string& path){
        return std::any_of(configs.begin(),configs.end(),[&](const Config& c){return contains(c,path);});
    }
    void retireFile(int wd,bool ignored=false){
        auto found=files.find(wd);if(found==files.end())return;
        fileDescriptors.erase(found->second);files.erase(found);detachedFiles.erase(wd);
        if(!ignored&&inotify_rm_watch(fd,wd)==0)retired.insert(wd);
    }
    void retireFiles(const std::string& path){
        std::vector<int> removed;
        for(const auto& entry:files)if(below(entry.second,path))removed.push_back(entry.first);
        for(int wd:removed)retireFile(wd);
    }
    void watchFile(const std::string& path){
        if(fileDescriptors.count(path)||!relevantFile(path))return;
        struct stat before{};
        if(lstat(path.c_str(),&before)<0){if(errno==ENOENT||errno==ENOTDIR)return;fail("moved file metadata");}
        if(!S_ISREG(before.st_mode))return; // Never follow a moved-in symbolic link.
        if(files.size()>=4096||files.size()+paths.size()>=MAX_WATCHES)throw Failure{ENOSPC,"pending file watch budget exceeded"};
        int wd=inotify_add_watch(fd,path.c_str(),IN_CLOSE_WRITE|IN_DELETE_SELF|IN_UNMOUNT|IN_DONT_FOLLOW);
        if(wd<0){if(errno==ENOENT||errno==ENOTDIR)return;fail("cannot watch moved file close");}
        if(retired.count(wd)||paths.count(wd)||files.count(wd))throw Failure{EINVAL,"ambiguous moved file watch alias"};
        files[wd]=path;fileDescriptors[path]=wd;
        struct stat after{};
        if(lstat(path.c_str(),&after)<0||!S_ISREG(after.st_mode)||before.st_dev!=after.st_dev||before.st_ino!=after.st_ino)retireFile(wd);
    }
    void moveFiles(const std::string& from,const std::string& to){
        retireFiles(to); // An atomic replacement must retire the previous destination inode.
        std::vector<int> removed;
        for(auto& entry:files)if(below(entry.second,from)){
            fileDescriptors.erase(entry.second);entry.second=to+entry.second.substr(from.size());
            fileDescriptors[entry.second]=entry.first;detachedFiles.erase(entry.first);
            if(!relevantFile(entry.second))removed.push_back(entry.first);
        }
        for(int wd:removed)retireFile(wd);
    }
    void tree(const std::string& root,bool recursive,std::set<std::string>& wanted){
        std::vector<std::string> pending{root};
        while(!pending.empty()) {
            auto path=std::move(pending.back());pending.pop_back();
            struct stat st{};if(lstat(path.c_str(),&st)<0){if(errno==ENOENT||errno==ENOTDIR)continue;fail("watch root metadata");}
            if(!S_ISDIR(st.st_mode)||S_ISLNK(st.st_mode))continue;
            watch(path,wanted);if(!recursive)continue;
            DIR* dir=opendir(path.c_str());if(!dir){if(errno==ENOENT)continue;fail("enumerate watch directories");}
            try{errno=0;while(auto* entry=readdir(dir)){
                if(!strcmp(entry->d_name,".")||!strcmp(entry->d_name,".."))continue;
                std::string next=join(path,entry->d_name);struct stat child{};
                if(lstat(next.c_str(),&child)<0){if(errno==ENOENT){errno=0;continue;}fail("enumerate child metadata");}
                if(S_ISDIR(child.st_mode)&&!S_ISLNK(child.st_mode)){
                    if(pending.size()+wanted.size()>=MAX_WATCHES)throw Failure{ENOSPC,"directory watch budget exceeded"};
                    pending.push_back(std::move(next));
                }
                errno=0;
            }if(errno)fail("enumerate watch directories");}catch(...){closedir(dir);throw;}
            closedir(dir);
        }
    }
    void rebuild(){
        // A moved-out inode must be detached before a replacement at the old pathname is added.
        for(int wd:detached){auto it=paths.find(wd);if(it!=paths.end()){
            descriptors.erase(it->second);paths.erase(it);if(inotify_rm_watch(fd,wd)==0)retired.insert(wd);
        }}
        detached.clear();
        std::set<std::string> wanted;
        for(const auto& config:configs){
            // Ancestors keep an exact pathname observable through deletion and atomic replacement.
            std::string p=parent(config.path);bool anchored=false;
            while(!p.empty()){
                // A readable parent anchors replacement/recreation. Higher ancestors
                // may allow traversal but deny inotify, e.g. Android /data.
                anchored=watch(p,wanted,anchored)||anchored;
                if(p=="/")break;
                p=parent(p);
            }
            if(config.directory)tree(config.path,config.recursive,wanted);
        }
        std::vector<int> removed;
        for(const auto& row:paths)if(!wanted.count(row.second)||detached.count(row.first))removed.push_back(row.first);
        for(int wd:removed){descriptors.erase(paths.at(wd));paths.erase(wd);detached.erase(wd);if(inotify_rm_watch(fd,wd)==0)retired.insert(wd);}
    }
    bool relevantDirectory(const std::string& p){
        return std::any_of(configs.begin(),configs.end(),[&](const Config& c){return below(c.path,p)||(c.directory&&contains(c,p));});
    }
    void emit(uint32_t kind,const std::string& path,const std::string& oldPath,const std::string& newPath,bool directory,uint32_t proof,uint32_t cookie,bool announced=false){
        if(!active)return;
        for(size_t i=0;i<configs.size();i++){
            const auto& c=configs[i];if(!contains(c,path)&&!contains(c,oldPath)&&!contains(c,newPath))continue;
            // A split kernel read may already have announced the source side. Do not
            // duplicate that movement for the same subscription; still deliver completion proof.
            bool seen=announced&&contains(c,oldPath);
            if(seen&&proof==0)continue;
            Bytes b;b.put32(3);b.put32(i);b.put32(seen?5:kind);b.put32(directory?1:0);b.put32(proof);b.put32(cookie);
            b.putstr(contains(c,newPath)?newPath:path);b.putstr(oldPath);b.putstr(newPath);frame(std::move(b));
        }
    }
    void events(){
        std::vector<Raw> batch;alignas(inotify_event) char buffer[65536];
        for(;;){ssize_t n=read(fd,buffer,sizeof(buffer));if(n<0&&errno==EINTR)continue;if(n<0&&errno==EAGAIN)break;if(n<=0)fail("inotify read");
            for(size_t at=0;at<static_cast<size_t>(n);){
                auto* e=reinterpret_cast<inotify_event*>(buffer+at);at+=sizeof(inotify_event)+e->len;
                if(e->mask&IN_Q_OVERFLOW)throw Failure{ENOBUFS,"inotify overflow; completion evidence invalidated"};
                if(batch.size()>=MAX_EVENTS)throw Failure{ENOBUFS,"file event batch overflow"};
                batch.push_back({e->wd,e->len?e->name:"",e->mask,e->cookie});
            }
        }
        bool rebuildNeeded=false;
        for(const auto& e:batch){
            if(e.mask&IN_IGNORED){
                if(retired.erase(e.wd))continue;
                retireFile(e.wd,true);
                auto found=paths.find(e.wd);if(found!=paths.end()){descriptors.erase(found->second);paths.erase(found);}
                detached.erase(e.wd);continue;
            }
            auto file=files.find(e.wd);
            if(file!=files.end()){
                if(e.mask&IN_UNMOUNT)throw Failure{ENODEV,"watched storage was unmounted"};
                if(e.mask&IN_CLOSE_WRITE){
                    const std::string path=file->second;bool visible=!detachedFiles.count(e.wd);
                    retireFile(e.wd);
                    if(visible){if(closed.size()>=4096)closed.clear();closed.insert(path);emit(5,path,"","",false,1,0);}
                }else if(e.mask&IN_DELETE_SELF)retireFile(e.wd);
                continue;
            }
            auto found=paths.find(e.wd);if(found==paths.end()||detached.count(e.wd))continue;
            const std::string path=e.name.empty()?found->second:join(found->second,e.name.c_str());
            bool directory=(e.mask&IN_ISDIR)!=0;
            if(e.mask&IN_UNMOUNT)throw Failure{ENODEV,"watched storage was unmounted"};
            if(e.mask&(IN_CREATE|IN_MODIFY|IN_OPEN|IN_DELETE|IN_DELETE_SELF))closed.erase(path);
            if(e.mask&IN_CLOSE_WRITE){
                // fsnotify queues the parent mark before the inode mark. Retire
                // the supplemental mark before its duplicate, even across reads.
                auto pending=fileDescriptors.find(path);if(pending!=fileDescriptors.end())retireFile(pending->second);
                if(closed.size()>=4096)closed.clear();
                closed.insert(path);emit(5,path,"","",directory,1,0);
            }
            if(e.mask&IN_MOVED_FROM){
                if(moves.size()>=4096)moves.clear(); // losing a cookie can only remove a strict proof
                moves[e.cookie]={path,closed.erase(path)>0,directory,false};
                for(const auto& entry:files)if(below(entry.second,path))detachedFiles.insert(entry.first);
                if(directory)for(const auto& entry:paths)if(below(entry.second,path))detached.insert(entry.first);
            }
            if(e.mask&IN_MOVED_TO){
                auto from=moves.find(e.cookie);std::string old=from==moves.end()?"":from->second.path;
                bool proof=from!=moves.end()&&from->second.closed;
                bool announced=from!=moves.end()&&from->second.announced;
                if(!old.empty())moveFiles(old,path);else retireFiles(path);
                if(directory&&!old.empty()) {
                    for(auto& entry:paths)if(below(entry.second,old)){
                        descriptors.erase(entry.second);entry.second=path+entry.second.substr(old.size());
                        descriptors[entry.second]=entry.first;detached.erase(entry.first);
                    }
                }
                closed.erase(path);if(proof)closed.insert(path);
                if(!directory&&!proof)watchFile(path);
                emit(3,path,old,path,directory,proof?2:3,e.cookie,announced);
                if(from!=moves.end())moves.erase(from);
            }
            if(e.mask&IN_CREATE)emit(1,path,"","",directory,0,0);
            if(e.mask&(IN_MODIFY|IN_ATTRIB))emit(2,path,"","",directory,0,0);
            if(e.mask&(IN_DELETE|IN_DELETE_SELF))retireFiles(path);
            if(e.mask&IN_DELETE)emit(4,path,"","",directory,0,0);
            if(((directory&&(e.mask&(IN_CREATE|IN_DELETE|IN_MOVED_FROM|IN_MOVED_TO)))||(e.mask&(IN_DELETE_SELF|IN_MOVE_SELF)))&&relevantDirectory(path))rebuildNeeded=true;
        }
        while(!detachedFiles.empty())retireFile(*detachedFiles.begin());
        for(auto& entry:moves)if(!entry.second.announced){
            emit(3,entry.second.path,entry.second.path,"",entry.second.directory,0,entry.first);entry.second.announced=true;
        }
        if(rebuildNeeded){closed.clear();rebuild();}
    }
    void flush(){
        while(!output.empty()){
            const auto& b=output.front();ssize_t n=write(1,b.data()+outputAt,b.size()-outputAt);
            if(n<0&&errno==EINTR)continue;
            if(n<0&&errno==EAGAIN)return;
            if(n<=0)throw Failure{EPIPE,"event reader closed"};
            outputAt+=n;outputBytes-=n;if(outputAt==b.size()){output.pop_front();outputAt=0;}
        }
    }
public:
    ~Watcher(){if(fd>=0)close(fd);}
    void run(){
        Bytes size;size.data.resize(4);if(!read_all(0,size.data.data(),4))return;
        uint32_t n=size.u32();if(n<12||n>MAX_CONFIGS*4120)throw Failure{EPROTO,"invalid watch configuration size"};
        Bytes b;b.data.resize(n);if(!read_all(0,b.data.data(),n))throw Failure{EPROTO,"incomplete watch configuration"};
        if(b.u32()!=MAGIC||b.u32()!=VERSION)throw Failure{EPROTO,"watch protocol mismatch"};
        uint32_t count=b.u32();if(count==0||count>MAX_CONFIGS)throw Failure{EINVAL,"watch subscription budget"};
        for(uint32_t i=0;i<count;i++){
            std::string p=b.str();uint32_t flags=b.u32();if(p.empty()||p[0]!='/'||flags>3||p=="/"||p.find("/../")!=std::string::npos)throw Failure{EINVAL,"invalid watch path"};
            // Resolve the existing prefix once; preserve missing suffixes without following future symlinks.
            std::string prefix=p,suffix;char canonical[PATH_MAX];
            while(!realpath(prefix.c_str(),canonical)){if(errno!=ENOENT&&errno!=ENOTDIR)fail("watch path resolution");std::string up=parent(prefix);if(up==prefix||up.empty())fail("watch ancestor");suffix=prefix.substr(up.size())+suffix;prefix=up;}
            p=std::string(canonical)+(std::string(canonical)=="/"&&!suffix.empty()?suffix.substr(1):suffix);
            configs.push_back({p,(flags&1)!=0,(flags&2)!=0});
        }b.done();
        fd=inotify_init1(IN_NONBLOCK|IN_CLOEXEC);if(fd<0)fail("inotify initialization");
        if(fcntl(1,F_SETFL,fcntl(1,F_GETFL)|O_NONBLOCK)<0)fail("event output mode");
        Bytes hello;hello.put32(1);hello.put32(VERSION);hello.put32(getpid());hello.put32(geteuid());frame(std::move(hello));
        rebuild();events();closed.clear();active=true;status(2,"");
        for(;;){
            flush();pollfd fds[3]={{0,POLLIN,0},{fd,POLLIN,0},{1,static_cast<short>(output.empty()?0:POLLOUT),0}};
            int ready=poll(fds,3,-1);if(ready<0&&errno==EINTR)continue;if(ready<0)fail("file event wait");
            if(fds[0].revents&(POLLIN|POLLHUP|POLLERR|POLLNVAL))return; // EOF or explicit stop retires only this process.
            if(fds[2].revents&(POLLHUP|POLLERR|POLLNVAL))return;
            if(fds[1].revents&POLLIN)events();
        }
    }
};
int run(){
    try{Watcher watcher;watcher.run();return 0;}
    catch(const Failure& e){fprintf(stderr,"hukori-file-watch: %s (errno=%d)\n",e.text.c_str(),e.code);return 1;}
    catch(...){fprintf(stderr,"hukori-file-watch: unexpected failure\n");return 1;}
}
} // namespace hukori_watch
} // namespace
