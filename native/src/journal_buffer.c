// Collect logcat through a pipe, flushing a bounded RAM buffer every minute.
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

static volatile sig_atomic_t stopping;
static void stop(int sig) { (void)sig; stopping = 1; }
static int64_t millis(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}
static int flush(int fd, const unsigned char *buf, size_t len) {
    while (len) {
        ssize_t n = write(fd, buf, len);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return -1;
        buf += n;
        len -= (size_t)n;
    }
    return 0;
}
int main(int argc, char **argv) {
    if (argc < 4) return 2;
    uint64_t limit = strtoull(argv[2], NULL, 10), total = 0;
    if (!limit) return 2;
    int fd = open(argv[1], O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0644);
    if (fd < 0) { perror("open journal"); return 1; }
    int pipes[2];
    if (pipe(pipes) < 0) { close(fd); return 1; }
    struct sigaction action = {0};
    action.sa_handler = stop;
    sigaction(SIGTERM, &action, NULL);
    sigaction(SIGINT, &action, NULL);
    pid_t child = fork();
    if (child == 0) {
        signal(SIGTERM, SIG_DFL);
        signal(SIGINT, SIG_DFL);
        close(pipes[0]);
        dup2(pipes[1], STDOUT_FILENO);
        close(pipes[1]);
        execvp(argv[3], argv + 3);
        _exit(127);
    }
    close(pipes[1]);
    if (child < 0) { close(pipes[0]); close(fd); return 1; }
    static unsigned char buf[1024 * 1024];
    size_t used = 0;
    int result = 0, child_stopped = 0;
    int64_t deadline = millis() + 60000;
    while (total < limit) {
        if (stopping && !child_stopped) {
            kill(child, SIGTERM);
            child_stopped = 1;
            deadline = millis() + 2000;
        }
        int64_t remaining = deadline - millis();
        if (used == sizeof(buf) || remaining <= 0) {
            if (flush(fd, buf, used) < 0) { perror("write journal"); result = 1; used = 0; break; }
            used = 0;
            deadline = millis() + 60000;
            if (child_stopped && remaining <= 0) break;
            if (child_stopped) deadline = millis() + 2000;
            remaining = child_stopped ? 2000 : 60000;
        }
        struct pollfd p = { .fd = pipes[0], .events = POLLIN };
        int ready = poll(&p, 1, (int)remaining);
        if (ready < 0 && errno == EINTR) continue;
        if (ready < 0) { result = 1; break; }
        if (!ready) continue;
        size_t room = sizeof(buf) - used;
        if (limit - total < room) room = (size_t)(limit - total);
        ssize_t n = read(pipes[0], buf + used, room);
        if (n < 0 && errno == EINTR) continue;
        if (n < 0) { result = 1; break; }
        if (!n) break;
        used += (size_t)n;
        total += (uint64_t)n;
    }
    if (flush(fd, buf, used) < 0) { perror("write journal"); result = 1; }
    close(pipes[0]);
    kill(child, SIGTERM);
    while (waitpid(child, NULL, 0) < 0 && errno == EINTR) {}
    if (close(fd) < 0) { perror("close journal"); result = 1; }
    return result;
}
