#include <jni.h>
#include <unistd.h>
#include <fcntl.h>
#include <signal.h>
#include <sys/prctl.h>
#include <sys/wait.h>
#include <sys/syscall.h>
#include <time.h>
#include <climits>
#include <cstdint>
#include <cstddef>
#include <cerrno>
#include <string>
#include <vector>
#include <mutex>
#include <map>

namespace {
// Never hand a reusable PID to Kotlin. Kill and final reap share this mutex;
// waitid(WNOWAIT) keeps the PID reserved until that final critical section.
std::mutex childrenMutex;
std::map<jlong,pid_t> children;
jlong nextHandle = 1;
std::string stringValue(JNIEnv* env, jbyteArray v) {
    // Kotlin supplies standard UTF-8; JNI's Modified UTF-8 would corrupt emoji paths.
    if (!v) { env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"),"workspace_session_argument_invalid"); return {}; }
    const jsize length=env->GetArrayLength(v);
    if(length>1024*1024) { env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"),"workspace_session_argument_invalid"); return {}; }
    std::string result(static_cast<size_t>(length),'\0');
    if(length) env->GetByteArrayRegion(v,0,length,reinterpret_cast<jbyte*>(&result[0]));
    if(result.find('\0')!=std::string::npos) env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"),"workspace_session_argument_invalid");
    return result;
}
std::vector<std::string> strings(JNIEnv* env, jobjectArray array) {
    std::vector<std::string> result;
    for (jsize i = 0; i < env->GetArrayLength(array); ++i) {
        auto item = static_cast<jbyteArray>(env->GetObjectArrayElement(array, i));
        result.push_back(stringValue(env, item));
        env->DeleteLocalRef(item);
    }
    return result;
}
void failure(JNIEnv* env) {
    env->ThrowNew(env->FindClass("java/io/IOException"), "workspace_proot_start_failed");
}

// These values are private copies in the single-threaded guardian after fork. A signal
// handler must never walk process state, allocate, lock, or call JNI.
volatile sig_atomic_t guardianStop = 0;
void requestGuardianStop(int) { guardianStop = 1; }

void appendPid(char*& out, pid_t pid) {
    char digits[16]; unsigned n = 0;
    do { digits[n++] = static_cast<char>('0' + pid % 10); pid /= 10; } while (pid > 0);
    while (n) *out++ = digits[--n];
}

bool decimalPid(const char* text, size_t length, pid_t& pid) {
    if (!length) return false;
    pid = 0;
    for (size_t i = 0; i < length; ++i) {
        const char c = text[i];
        if (c < '0' || c > '9' || pid > (INT_MAX - (c - '0')) / 10) return false;
        pid = pid * 10 + c - '0';
    }
    return pid > 0;
}

// Do not require /proc/PID/task/TID/children: several supported Android kernels omit it.
// Parse the PPID after the LAST ')' because a process name may itself contain ')'.
bool processParent(int procFd, const char* name, pid_t expected, pid_t& parent) {
    const int processFd = openat(procFd, name, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (processFd < 0) return false;
    const int statFd = openat(processFd, "stat", O_RDONLY | O_CLOEXEC);
    close(processFd);
    if (statFd < 0) return false;
    char buffer[4096]; ssize_t count;
    do { count = read(statFd, buffer, sizeof(buffer)); } while (count < 0 && errno == EINTR);
    close(statFd);
    if (count <= 0 || count == sizeof(buffer)) return false;
    size_t first = 0;
    while (first < static_cast<size_t>(count) && buffer[first] >= '0' && buffer[first] <= '9') ++first;
    pid_t found;
    if (!decimalPid(buffer, first, found) || found != expected) return false;
    ssize_t closing = count - 1;
    while (closing >= 0 && buffer[closing] != ')') --closing;
    if (closing < 0 || closing + 4 >= count || buffer[closing + 1] != ' ' || buffer[closing + 3] != ' ') return false;
    size_t begin = static_cast<size_t>(closing + 4), end = begin;
    while (end < static_cast<size_t>(count) && buffer[end] >= '0' && buffer[end] <= '9') ++end;
    // PPID may be zero only for kernel/init special cases; those are never our children.
    if (!decimalPid(buffer + begin, end - begin, parent)) return false;
    return true;
}

struct ProcDirEntry {
    uint64_t inode;
    int64_t offset;
    unsigned short length;
    unsigned char type;
    char name[1];
};

// This supervisor never execs, so CLOEXEC alone would retain every inherited app FD:
// e.g. another session's stdin writer would prevent EOF for that session indefinitely.
// Only this invocation's pipes may survive. Iterate the real FD set, not RLIMIT_NOFILE.
bool closeInheritedDescriptors(const int retained[], size_t retainedCount) {
    const int directory = open("/proc/self/fd", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (directory < 0) return false;
    alignas(8) char buffer[4096];
    for (;;) {
        long count;
        do { count = syscall(SYS_getdents64, directory, buffer, sizeof(buffer)); } while (count < 0 && errno == EINTR);
        if (count <= 0) {
            close(directory);
            if (count < 0) return false;
            break;
        }
        for (size_t at = 0; at < static_cast<size_t>(count);) {
            const auto* item = reinterpret_cast<const ProcDirEntry*>(buffer + at);
            const size_t prefix = offsetof(ProcDirEntry, name);
            if (at + prefix + 1 > static_cast<size_t>(count) || item->length <= prefix ||
                    at + item->length > static_cast<size_t>(count)) { close(directory); return false; }
            size_t length = 0;
            while (prefix + length < item->length && item->name[length]) ++length;
            if (prefix + length == item->length) { close(directory); return false; }
            pid_t fd = 0;
            if ((length == 1 && item->name[0] == '0') || decimalPid(item->name, length, fd)) {
                bool keep = fd == directory;
                for (size_t i = 0; i < retainedCount && !keep; ++i) keep = fd == retained[i];
                if (!keep) close(fd);
            }
            at += item->length;
        }
    }
    // Keep internal proc/status FDs above stdio. Otherwise dup2 in the command could
    // overwrite the exec-status writer and falsely report successful exec by EOF.
    const int nullFd = open("/dev/null", O_RDWR | O_CLOEXEC);
    if (nullFd < 0) return false;
    for (int fd = 0; fd < 3; ++fd) {
        bool keep = false;
        for (size_t i = 0; i < retainedCount && !keep; ++i) keep = fd == retained[i];
        if (!keep && (dup2(nullFd, fd) < 0 || fcntl(fd, F_SETFD, FD_CLOEXEC) < 0)) {
            if (nullFd > 2) close(nullFd);
            return false;
        }
    }
    if (nullFd > 2) close(nullFd);
    return true;
}

// A numeric /proc entry is only signalled after checking PPID=guardian and waitable child.
// /proc/PID directory ownership is NOT a UID test: PR_SET_DUMPABLE=0 makes it root-owned.
// This single thread does not reap during the scan. Its children therefore retain their
// PIDs as zombies if they exit between stat and kill; unrelated processes are never killed.
bool killOwnChildren(int procFd) {
    if (lseek(procFd, 0, SEEK_SET) < 0) return false;
    alignas(8) char buffer[4096];
    for (;;) {
        long count;
        do { count = syscall(SYS_getdents64, procFd, buffer, sizeof(buffer)); } while (count < 0 && errno == EINTR);
        if (count <= 0) return count == 0;
        for (size_t at = 0; at < static_cast<size_t>(count);) {
            const auto* item = reinterpret_cast<const ProcDirEntry*>(buffer + at);
            const size_t prefix = offsetof(ProcDirEntry, name);
            if (at + prefix + 1 > static_cast<size_t>(count) || item->length <= prefix ||
                    at + item->length > static_cast<size_t>(count)) return false;
            size_t length = 0;
            while (prefix + length < item->length && item->name[length]) ++length;
            if (prefix + length == item->length) return false;
            pid_t pid, parent;
            if (decimalPid(item->name, length, pid) && pid != getpid() &&
                    processParent(procFd, item->name, pid, parent) && parent == getpid()) {
                siginfo_t child{};
                // No reap here: ownership and the PID stay reserved until the scan ends.
                int owned;
                do { owned = waitid(P_PID, static_cast<id_t>(pid), &child, WEXITED | WNOHANG | WNOWAIT); }
                while (owned < 0 && errno == EINTR);
                if (owned == 0) kill(pid, SIGKILL);
            }
            at += item->length;
        }
    }
}

int exitCode(int status) {
    return WIFEXITED(status) ? WEXITSTATUS(status) :
        (WIFSIGNALED(status) ? 128 + WTERMSIG(status) : 127);
}

// Do not report completion or release a runtime lease until every adopted child has
// actually been reaped. Even a stopped PRoot cannot prevent this cleanup.
void reapOwnedTree(int childrenFd, pid_t command, int& commandStatus, bool& commandReaped) {
    for (;;) {
        killOwnChildren(childrenFd);
        for (;;) {
            int status = 0;
            const pid_t child = waitpid(-1, &status, WNOHANG);
            if (child > 0) {
                if (child == command) { commandStatus = status; commandReaped = true; }
                continue;
            }
            if (child < 0 && errno == EINTR) continue;
            if (child < 0 && errno == ECHILD) return;
            break;
        }
        // A D-state child may need more time. Keep ownership rather than falsely return.
        const timespec pause{0, 10 * 1000 * 1000};
        nanosleep(&pause, nullptr);
    }
}

void stopAndReapGuardian(pid_t pid) {
    kill(pid, SIGTERM);
    while (waitpid(pid, nullptr, 0) < 0 && errno == EINTR) {}
}

void closeCommandPipes(int in[2], int out[2], int err[2], bool preserveStandard) {
    int* pipes[3] = {in, out, err};
    for (int i = 0; i < 3; ++i) for (int j = 0; j < 2; ++j) {
        const int fd = pipes[i][j];
        if (!preserveStandard || fd > 2) close(fd);
    }
}

// Runs only in a fork child and only uses async-signal-safe libc/Linux syscalls.
// The guardian never execs: it remains a subreaper with an installed death handler.
[[noreturn]] void guardian(pid_t parent, pid_t parentThread, const char* directory,
        char* const argv[], char* const envp[], int in[2], int out[2], int err[2], int handshake[2]) {
    close(handshake[0]);
    struct sigaction action{};
    action.sa_handler = requestGuardianStop;
    sigemptyset(&action.sa_mask);
    const char bad = 1;
    int childrenFd = -1;
    // SIGCHLD must retain waitable children even if ART inherited SIG_IGN/NOCLDWAIT.
    struct sigaction childAction{}; childAction.sa_handler = SIG_DFL;
    sigemptyset(&childAction.sa_mask);
    // Parent death may close the handshake reader while command cleanup is still needed.
    // A failed notification must return EPIPE, never kill the subreaper before it reaps.
    struct sigaction pipeAction{}, originalPipeAction{}; pipeAction.sa_handler = SIG_IGN;
    sigemptyset(&pipeAction.sa_mask);
    sigset_t unblocked; sigemptyset(&unblocked); sigaddset(&unblocked, SIGTERM); sigaddset(&unblocked, SIGCHLD);
    const int retained[] = {in[0], in[1], out[0], out[1], err[0], err[1], handshake[1]};
    if (sigaction(SIGTERM, &action, nullptr) != 0 || sigaction(SIGCHLD, &childAction, nullptr) != 0 ||
            sigaction(SIGPIPE, &pipeAction, &originalPipeAction) != 0 ||
            sigprocmask(SIG_UNBLOCK, &unblocked, nullptr) != 0 ||
            prctl(PR_SET_CHILD_SUBREAPER, 1) != 0 || prctl(PR_SET_PDEATHSIG, SIGTERM) != 0 ||
            getppid() != parent || syscall(SYS_tgkill, parent, parentThread, 0) != 0 ||
            guardianStop || setpgid(0, 0) != 0 ||
            !closeInheritedDescriptors(retained, sizeof(retained) / sizeof(retained[0])) ||
            (childrenFd = open("/proc", O_RDONLY | O_DIRECTORY | O_CLOEXEC)) < 0) {
        write(handshake[1], &bad, 1); _exit(127);
    }
    char ownName[16]; char* nameEnd = ownName; appendPid(nameEnd, getpid()); *nameEnd = 0;
    pid_t observedParent;
    if (!processParent(childrenFd, ownName, getpid(), observedParent) ||
            observedParent != parent || !killOwnChildren(childrenFd)) {
        write(handshake[1], &bad, 1); _exit(127);
    }
    int execStatus[2];
    if (pipe2(execStatus, O_CLOEXEC) != 0) { write(handshake[1], &bad, 1); _exit(127); }
    const pid_t command = fork();
    if (command < 0) { write(handshake[1], &bad, 1); _exit(127); }
    if (command == 0) {
        close(execStatus[0]); close(handshake[1]); close(childrenFd);
        // User commands must not inherit the guardian's catch handler/mask.
        struct sigaction normal{}; normal.sa_handler = SIG_DFL; sigemptyset(&normal.sa_mask);
        sigset_t mask; sigemptyset(&mask);
        if (sigaction(SIGTERM, &normal, nullptr) != 0 || sigaction(SIGCHLD, &normal, nullptr) != 0 ||
                sigaction(SIGPIPE, &originalPipeAction, nullptr) != 0 ||
                sigprocmask(SIG_SETMASK, &mask, nullptr) != 0 || setpgid(0, 0) != 0 ||
                chdir(directory) != 0 || dup2(in[0], 0) < 0 || dup2(out[1], 1) < 0 || dup2(err[1], 2) < 0 ||
                fcntl(0, F_SETFD, 0) < 0 || fcntl(1, F_SETFD, 0) < 0 || fcntl(2, F_SETFD, 0) < 0) {
            write(execStatus[1], &bad, 1); _exit(127);
        }
        closeCommandPipes(in, out, err, true);
        execve(argv[0], argv, envp);
        write(execStatus[1], &bad, 1); _exit(127);
    }
    close(execStatus[1]);
    closeCommandPipes(in, out, err, false);
    char execFailed;
    ssize_t ready = -1;
    const int readFlags = fcntl(execStatus[0], F_GETFL);
    if (readFlags >= 0 && fcntl(execStatus[0], F_SETFL, readFlags | O_NONBLOCK) == 0) {
        while (!guardianStop) {
            ready = read(execStatus[0], &execFailed, 1);
            if (ready >= 0 || (errno != EINTR && errno != EAGAIN && errno != EWOULDBLOCK)) break;
            const timespec pause{0, 10 * 1000 * 1000}; nanosleep(&pause, nullptr);
        }
    }
    close(execStatus[0]);
    const bool started = ready == 0 && !guardianStop;
    if (!started) write(handshake[1], &bad, 1);
    close(handshake[1]);
    int status = 0; bool reaped = false;
    while (started && !guardianStop && !reaped) {
        int childStatus = 0;
        const pid_t child = waitpid(-1, &childStatus, WNOHANG);
        if (child == command) { status = childStatus; reaped = true; }
        else if (child < 0 && errno != EINTR) break;
        else if (child == 0) {
            // A death signal between the loop check and waitpid must not be lost.
            const timespec pause{0, 50 * 1000 * 1000}; nanosleep(&pause, nullptr);
        }
    }
    reapOwnedTree(childrenFd, command, status, reaped);
    close(childrenFd);
    _exit(started && reaped ? exitCode(status) : 127);
}
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_me_rerere_workspace_WorkspaceSessionProcess_00024Native_spawn(
        JNIEnv* env, jobject, jobjectArray args, jbyteArray cwd, jobjectArray environment) {
    auto argvStrings = strings(env, args);
    auto envStrings = strings(env, environment);
    auto directory = stringValue(env, cwd);
    if (env->ExceptionCheck()) return nullptr;
    if (argvStrings.empty() || argvStrings[0].empty() || argvStrings[0][0] != '/') {
        failure(env); return nullptr;
    }
    std::vector<char*> argv, envp;
    for (auto& arg : argvStrings) argv.push_back(const_cast<char*>(arg.c_str()));
    for (auto& value : envStrings) envp.push_back(const_cast<char*>(value.c_str()));
    argv.push_back(nullptr); envp.push_back(nullptr);
    int in[2] = {-1,-1}, out[2] = {-1,-1}, err[2] = {-1,-1}, handshake[2] = {-1,-1};
    auto cleanup = [&] { for (int* pipe : {in, out, err, handshake})
        for (int fd : {pipe[0],pipe[1]}) if (fd >= 0) close(fd); };
    if (pipe2(in, O_CLOEXEC) || pipe2(out, O_CLOEXEC) || pipe2(err, O_CLOEXEC) ||
            pipe2(handshake, O_CLOEXEC)) { cleanup(); failure(env); return nullptr; }
    const pid_t parent = getpid();
    const pid_t parentThread = static_cast<pid_t>(syscall(SYS_gettid));
    const pid_t pid = fork();
    if (pid < 0) { cleanup(); failure(env); return nullptr; }
    if (pid == 0) {
        guardian(parent, parentThread, directory.c_str(), argv.data(), envp.data(), in, out, err, handshake);
    }
    close(handshake[1]); handshake[1] = -1;
    char bad;
    ssize_t n; do { n = read(handshake[0], &bad, 1); } while (n < 0 && errno == EINTR);
    if (n != 0) { stopAndReapGuardian(pid);
        cleanup(); failure(env); return nullptr; }
    close(in[0]); close(out[1]); close(err[1]); close(handshake[0]);
    jlongArray result = env->NewLongArray(4);
    if (!result) { stopAndReapGuardian(pid); close(out[0]); close(err[0]); close(in[1]); return nullptr; }
    jlong handle;
    try {
        std::lock_guard<std::mutex> lock(childrenMutex);
        handle = nextHandle++;
        children.emplace(handle,pid);
    } catch (...) {
        stopAndReapGuardian(pid); close(out[0]); close(err[0]); close(in[1]); failure(env); return nullptr;
    }
    jlong values[4] = {handle, out[0], err[0], in[1]};
    env->SetLongArrayRegion(result,0,4,values);
    return result;
}

extern "C" JNIEXPORT jint JNICALL
Java_me_rerere_workspace_WorkspaceSessionProcess_00024Native_waitFor(JNIEnv*, jobject, jlong handle) {
    pid_t pid;
    {
        std::lock_guard<std::mutex> lock(childrenMutex);
        auto it=children.find(handle); if(it==children.end()) return -1;
        pid=it->second;
    }
    siginfo_t info{};
    int observed;
    do { observed=waitid(P_PID,static_cast<id_t>(pid),&info,WEXITED|WNOWAIT); } while(observed<0 && errno==EINTR);
    const int observedError=observed<0 ? errno : 0;
    std::lock_guard<std::mutex> lock(childrenMutex);
    auto it=children.find(handle); if(it==children.end()) return -1;
    if(observedError==ECHILD) { children.erase(it); return -1; }
    if(observed<0) { kill(pid,SIGTERM); }
    int status = 0;
    pid_t result;
    // No -1 completion while a child might still be alive. A rare waitid failure uses
    // kill+waitpid; retain the handle and runtime lease until actual reap / ECHILD.
    do { result = waitpid(pid,&status,0); if(result<0 && errno!=EINTR && errno!=ECHILD) usleep(100000); }
    while(result<0 && errno!=ECHILD);
    children.erase(it);
    if (result < 0) return -1;
    return WIFEXITED(status) ? WEXITSTATUS(status) : (WIFSIGNALED(status) ? 128+WTERMSIG(status) : -1);
}
extern "C" JNIEXPORT void JNICALL
Java_me_rerere_workspace_WorkspaceSessionProcess_00024Native_kill(JNIEnv*, jobject, jlong handle, jboolean) {
    std::lock_guard<std::mutex> lock(childrenMutex);
    auto it=children.find(handle); if(it==children.end()) return;
    const pid_t pid=it->second;
    // Both stop and force ask the guardian to kill/reap its owned tree. Killing the
    // guardian itself would lose its subreaper ownership and leak detached tracees.
    kill(pid,SIGTERM);
}
