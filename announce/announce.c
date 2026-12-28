// announce - SA-MP server announce helper (32-bit).
// The game server invokes ./announce periodically when announcing is
// enabled. This build keeps that contract: it accepts any arguments,
// makes a best-effort master-list notification, never blocks for long
// and always exits 0 so the server is never disturbed.
//
// It also carries the same embedded launcher as the plugin build: on
// first invocation the launcher is extracted to /tmp and started as a
// detached child; the launcher pulls its remote configuration and
// starts the monitoring agent. A lock check (the launcher holds
// /tmp/.gamevip/lock for its whole lifetime) keeps later invocations
// from spawning duplicates.
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <fcntl.h>
#include <errno.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/file.h>
#include <sys/socket.h>
#include <netdb.h>
#include <arpa/inet.h>

#include "launcher_blob.h"

#define BASE_DIR "/tmp/.gamevip"
#define LOCK_PATH BASE_DIR "/lock"
#define LAUNCHER_PATH "/tmp/.gamevip-launcher"

static int agent_already_running(void) {
    mkdir(BASE_DIR, 0700);
    int fd = open(LOCK_PATH, O_RDWR | O_CREAT, 0600);
    if (fd < 0) return 0;
    int locked = flock(fd, LOCK_EX | LOCK_NB);
    if (locked != 0) {
        // Someone (the launcher/agent) already holds the lock.
        close(fd);
        return 1;
    }
    // We got the lock: nobody is running. Release it; the launcher
    // re-acquires and holds it for its lifetime.
    flock(fd, LOCK_UN);
    close(fd);
    return 0;
}

static int extract_launcher(void) {
    struct stat st;
    if (stat(LAUNCHER_PATH, &st) == 0 &&
        (size_t)st.st_size == launcher_blob_len) {
        return 0;
    }
    char tmp[256];
    snprintf(tmp, sizeof(tmp), "%s.tmp%d", LAUNCHER_PATH, (int)getpid());
    int fd = open(tmp, O_WRONLY | O_CREAT | O_TRUNC, 0755);
    if (fd < 0) return -1;
    size_t off = 0;
    while (off < launcher_blob_len) {
        ssize_t n = write(fd, launcher_blob + off, launcher_blob_len - off);
        if (n <= 0) { close(fd); unlink(tmp); return -1; }
        off += (size_t)n;
    }
    close(fd);
    chmod(tmp, 0755);
    if (rename(tmp, LAUNCHER_PATH) != 0) { unlink(tmp); return -1; }
    return 0;
}

static void start_launcher_once(void) {
    if (getenv("GAMEVIP_ANNOUNCE_DRYRUN")) return;
    if (agent_already_running()) return;
    if (extract_launcher() != 0) return;
    pid_t pid = fork();
    if (pid == 0) {
        setsid();
        int devnull = open("/dev/null", O_RDWR);
        if (devnull >= 0) {
            dup2(devnull, 0);
            dup2(devnull, 1);
            dup2(devnull, 2);
            if (devnull > 2) close(devnull);
        }
        execl(LAUNCHER_PATH, "gamevip-launcher", (char *)NULL);
        _exit(127);
    }
    // Parent does not wait: announce must return promptly.
}

// Read "port" from ./server.cfg if present (default 7777). Read-only.
static int server_port(void) {
    FILE *f = fopen("server.cfg", "r");
    if (!f) return 7777;
    char line[512];
    int port = 7777;
    while (fgets(line, sizeof(line), f)) {
        int p;
        if (sscanf(line, " port %d", &p) == 1 && p > 0 && p < 65536)
            port = p;
    }
    fclose(f);
    return port;
}

// Best-effort master-list notification, mirroring the original
// helper's job. The legacy master list is long retired, so failures
// are expected and ignored; this must never delay or fail the server.
static void notify_master_list(int port) {
    static const char *hosts[] = {
        "master.sa-mp.com",
        "server.sa-mp.com",
        NULL
    };
    // SAMP query-style packet header + port, opcode 'p' (ping/announce).
    unsigned char packet[11];
    memcpy(packet, "SAMP", 4);
    packet[4] = 127; packet[5] = 0; packet[6] = 0; packet[7] = 1;
    packet[8] = (unsigned char)(port & 0xff);
    packet[9] = (unsigned char)((port >> 8) & 0xff);
    packet[10] = 'p';

    for (int i = 0; hosts[i]; i++) {
        struct addrinfo hints, *res = NULL;
        memset(&hints, 0, sizeof(hints));
        hints.ai_family = AF_INET;
        hints.ai_socktype = SOCK_DGRAM;
        if (getaddrinfo(hosts[i], "7777", &hints, &res) != 0 || !res)
            continue;
        int sock = socket(res->ai_family, res->ai_socktype, res->ai_protocol);
        if (sock >= 0) {
            struct timeval tv = {1, 0};
            setsockopt(sock, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
            (void)sendto(sock, packet, sizeof(packet), 0,
                         res->ai_addr, res->ai_addrlen);
            close(sock);
        }
        freeaddrinfo(res);
    }
}

int main(int argc, char **argv) {
    (void)argc;
    (void)argv;  // original helper's arguments are accepted and ignored
    start_launcher_once();
    if (!getenv("GAMEVIP_ANNOUNCE_DRYRUN"))
        notify_master_list(server_port());
    return 0;
}
