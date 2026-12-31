/*
 * isolated_vfs.c end to end, the way an engine meets it: this file is the
 * "engine", linked with plugin-native/enginehost_vfs_forward.c and the
 * --wrap flags from plugin-native/enginehost_vfs.cmake, against a shared
 * library holding isolated_vfs.c and a broker over two temporary
 * directories (vfs_test_broker.c). The game folder is mounted read-only
 * at /enginehost-test/game, the save folder writable at
 * /enginehost-test/save; neither path exists for real, so anything that
 * reaches libc instead of the layer fails visibly.
 *
 * Run by app/src/test/native/run.sh, in CI before the Gradle build.
 */
#define _GNU_SOURCE
#include <dirent.h>
#include <pthread.h>
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include "enginehost_vfs.h"

int vfs_test_mount(const char *virtual_root, const char *real_root, int which, int writable);
void vfs_test_fail_next_write(void);
void vfs_test_fail_next_write_in(int which);
void vfs_test_fail_next_commit_in(int which);
int vfs_test_aborted(void);
extern int __real_close(int fd);
const struct enginehost_vfs_table *ehvfs_table(void);
void vfs_test_watch_exit(void);
int vfs_test_exit_status(void);

static void *engine_thread_that_quits(void *unused) {
    (void) unused;
    exit(7);
}

#define GAME "/enginehost-test/game"
#define SAVE "/enginehost-test/save"

static int g_failures;

#define CHECK(condition) do { \
    if (!(condition)) { \
        fprintf(stderr, "FAIL %s:%d: %s (errno %d: %s)\n", __FILE__, __LINE__, #condition, errno, strerror(errno)); \
        g_failures++; \
    } \
} while (0)

static void write_real(const char *path, const char *content) {
    FILE *f = fopen(path, "wb");
    if (f == NULL) {
        perror(path);
        exit(2);
    }
    fputs(content, f);
    fclose(f);
}

static char *read_all(const char *path) {
    FILE *f = fopen(path, "rb");
    if (f == NULL) return NULL;
    static char buffer[4096];
    size_t n = fread(buffer, 1, sizeof buffer - 1, f);
    buffer[n] = '\0';
    fclose(f);
    return buffer;
}

/* Whether a real stage file is left beside `real_target` (the layer's listing would hide it). */
static int stage_left(const char *real_target) {
    char stage[4200];
    snprintf(stage, sizeof stage, "%s.isolated-write", real_target);
    struct stat info;
    return stat(stage, &info) == 0;
}

/* How many stage files are left anywhere directly in real directory `dir`. */
static int stages_in(const char *dir) {
    DIR *d = opendir(dir);
    if (d == NULL) return -1;
    int n = 0;
    struct dirent *e;
    while ((e = readdir(d)) != NULL) {
        size_t length = strlen(e->d_name);
        if (length > 15 && strcmp(e->d_name + length - 15, ".isolated-write") == 0) n++;
    }
    closedir(d);
    return n;
}

#define SESSIONS 3
#define WRITERS 3
#define ROUNDS 40

struct writer {
    const char *root;  /* the session's virtual save folder */
    int which;         /* its broker root, for injected failures */
    int number;
    int injects;       /* this writer makes the session's writes fail now and then */
    int failed;        /* saves that failed and were retried */
    int errors;        /* anything unexpected */
};

/*
 * One engine thread saving ROUNDS times: its own slot, and a save every writer of the
 * session shares (EBUSY while another writer has it staged, by contract; retried).
 */
static void *save_loop(void *argument) {
    struct writer *w = argument;
    char path[256], content[64];
    for (int round = 0; round < ROUNDS; round++) {
        for (int shared = 0; shared < 2; shared++) {
            if (shared) snprintf(path, sizeof path, "%s/shared.sav", w->root);
            else snprintf(path, sizeof path, "%s/slot%d.sav", w->root, w->number);
            snprintf(content, sizeof content, "%s %d %d", w->root, w->number, round);
            for (int attempt = 0; attempt < 1000; attempt++) {
                if (w->injects && round % 7 == 3 && attempt == 0) vfs_test_fail_next_write_in(w->which);
                FILE *f = fopen(path, "wb");
                if (f == NULL) {
                    if (errno != EBUSY) {
                        w->errors++;
                        break;
                    }
                    usleep(100);
                    continue;
                }
                setvbuf(f, NULL, _IONBF, 0);
                int wrote = fputs(content, f) >= 0;
                if (fclose(f) == 0 && wrote) break;
                w->failed++;
            }
        }
    }
    return NULL;
}

/*
 * Three sessions' save folders at once (the shape of a restart while the old runtime is still
 * going), each with three engine threads saving, one session failing writes now and then.
 * Every save must land in its own session's folder, and no stage may be left anywhere.
 */
static void concurrent_sessions(const char *base) {
    static char real[SESSIONS][4096], roots[SESSIONS][64];
    static const int which[SESSIONS] = { 1, 2, 3 };
    for (int s = 0; s < SESSIONS; s++) {
        if (s == 0) {
            snprintf(real[s], sizeof real[s], "%s/save", base);
            snprintf(roots[s], sizeof roots[s], "%s", SAVE);
        } else {
            snprintf(real[s], sizeof real[s], "%s/session%d", base, s);
            snprintf(roots[s], sizeof roots[s], "/enginehost-test/session%d", s);
            mkdir(real[s], 0755);
            CHECK(vfs_test_mount(roots[s], real[s], which[s], 1) == 0);
        }
    }
    int aborted_before = vfs_test_aborted();
    struct writer writers[SESSIONS][WRITERS];
    pthread_t threads[SESSIONS][WRITERS];
    for (int s = 0; s < SESSIONS; s++) {
        for (int t = 0; t < WRITERS; t++) {
            writers[s][t] = (struct writer) { roots[s], which[s], t, s == 1 && t == 0, 0, 0 };
            CHECK(pthread_create(&threads[s][t], NULL, save_loop, &writers[s][t]) == 0);
        }
    }
    int failed = 0;
    for (int s = 0; s < SESSIONS; s++) {
        for (int t = 0; t < WRITERS; t++) {
            CHECK(pthread_join(threads[s][t], NULL) == 0);
            CHECK(writers[s][t].errors == 0);
            failed += writers[s][t].failed;
        }
    }
    /* Failures really happened, and each one's stage was dropped. */
    CHECK(failed > 0);
    CHECK(vfs_test_aborted() - aborted_before >= failed);
    char path[4300], expected[128];
    for (int s = 0; s < SESSIONS; s++) {
        CHECK(stages_in(real[s]) == 0);
        for (int t = 0; t < WRITERS; t++) {
            snprintf(path, sizeof path, "%s/slot%d.sav", real[s], t);
            snprintf(expected, sizeof expected, "%s %d %d", roots[s], t, ROUNDS - 1);
            char *text = read_all(path);
            CHECK(text != NULL && strcmp(text, expected) == 0);
        }
        /* The shared save is some writer of this session's, never another session's. */
        snprintf(path, sizeof path, "%s/shared.sav", real[s]);
        char *text = read_all(path);
        CHECK(text != NULL && strncmp(text, roots[s], strlen(roots[s])) == 0 && text[strlen(roots[s])] == ' ');
        /* No reservation outlived its writer: every path opens for writing again. */
        snprintf(path, sizeof path, "%s/shared.sav", roots[s]);
        FILE *f = fopen(path, "ab");
        CHECK(f != NULL);
        if (f != NULL) CHECK(fclose(f) == 0);
    }
}

int main(void) {
    char base[4096];
    const char *tmp = getenv("TMPDIR");
    if (tmp == NULL || tmp[0] == '\0') tmp = "/tmp";
    int base_length = snprintf(base, sizeof base, "%s/enginehost-vfs-XXXXXX", tmp);
    if (base_length < 0 || (size_t) base_length >= sizeof base) return 2;
    if (mkdtemp(base) == NULL) {
        perror("mkdtemp");
        return 2;
    }
    char game[4096], save[4096], path[4096];
    snprintf(game, sizeof game, "%s/game", base);
    snprintf(save, sizeof save, "%s/save", base);
    mkdir(game, 0755);
    mkdir(save, 0755);
    snprintf(path, sizeof path, "%s/Sub", game);
    mkdir(path, 0755);
    snprintf(path, sizeof path, "%s/a.txt", game);
    write_real(path, "hello");
    snprintf(path, sizeof path, "%s/Sub/B.DAT", game);
    write_real(path, "0123456789");
    snprintf(path, sizeof path, "%s/old.sav", save);
    write_real(path, "abcdef");
    snprintf(path, sizeof path, "%s/raw-old.sav", save);
    write_real(path, "raw committed");
    snprintf(path, sizeof path, "%s/directory-file.sav", save);
    write_real(path, "committed");

    /* Unbound: the forwarder is libc, and the virtual roots do not exist. */
    errno = 0;
    CHECK(fopen(GAME "/a.txt", "rb") == NULL && errno == ENOENT);

    CHECK(vfs_test_mount(GAME, game, 0, 0) == 0);
    CHECK(vfs_test_mount(SAVE, save, 1, 1) == 0);
    enginehost_vfs_bind(ehvfs_table());

    /* Reading, exact and differently cased names. */
    char *text = read_all(GAME "/a.txt");
    CHECK(text != NULL && strcmp(text, "hello") == 0);
    text = read_all(GAME "/sub/b.dat");
    CHECK(text != NULL && strcmp(text, "0123456789") == 0);
    text = read_all(GAME "/./Sub/../a.txt");
    CHECK(text != NULL && strcmp(text, "hello") == 0);
    errno = 0;
    CHECK(fopen(GAME "/missing.txt", "rb") == NULL && errno == ENOENT);

    int fd = open(GAME "/Sub/B.DAT", O_RDONLY);
    CHECK(fd >= 0);
    if (fd >= 0) {
        char buffer[4] = { 0 };
        CHECK(lseek(fd, 3, SEEK_SET) == 3);
        CHECK(read(fd, buffer, 3) == 3 && memcmp(buffer, "345", 3) == 0);
        CHECK(close(fd) == 0);
    }

    /* stat and access. */
    struct stat info;
    CHECK(stat(GAME "/Sub/B.DAT", &info) == 0 && S_ISREG(info.st_mode) && info.st_size == 10);
    CHECK(stat(GAME "/sub", &info) == 0 && S_ISDIR(info.st_mode));
    CHECK(stat(GAME, &info) == 0 && S_ISDIR(info.st_mode));
    errno = 0;
    CHECK(stat(GAME "/nope", &info) == -1 && errno == ENOENT);
    errno = 0;
    CHECK(stat(GAME "/a.txt/inside", &info) == -1 && errno == ENOTDIR);
    CHECK(access(GAME "/a.txt", R_OK) == 0);
    errno = 0;
    CHECK(access(GAME "/a.txt", W_OK) == -1 && errno == EROFS);
    CHECK(lstat(GAME "/a.txt", &info) == 0 && info.st_size == 5);

    /* Listing. */
    DIR *dir = opendir(GAME);
    CHECK(dir != NULL);
    int seen = 0, saw_sub = 0;
    struct dirent *entry;
    while (dir != NULL && (entry = readdir(dir)) != NULL) {
        seen++;
        if (strcmp(entry->d_name, "Sub") == 0) saw_sub = entry->d_type == DT_DIR;
    }
    CHECK(seen == 4 && saw_sub);
    if (dir != NULL) {
        rewinddir(dir);
        CHECK(readdir(dir) != NULL);
        CHECK(closedir(dir) == 0);
    }
    struct dirent **names = NULL;
    int count = scandir(GAME "/Sub", &names, NULL, alphasort);
    CHECK(count == 3);
    for (int i = 0; i < count; i++) free(names[i]);
    free(names);

    /* The game folder is read-only. */
    errno = 0;
    CHECK(fopen(GAME "/new.txt", "wb") == NULL && errno == EROFS);
    errno = 0;
    CHECK(open(GAME "/a.txt", O_WRONLY) == -1 && errno == EROFS);
    errno = 0;
    CHECK(unlink(GAME "/a.txt") == -1 && errno == EROFS);

    /* A working directory inside the game folder. */
    CHECK(chdir(GAME "/sub") == 0);
    char cwd[4096];
    CHECK(getcwd(cwd, sizeof cwd) != NULL && strcmp(cwd, GAME "/Sub") == 0);
    text = read_all("b.dat");
    CHECK(text != NULL && strcmp(text, "0123456789") == 0);
    text = read_all("../a.txt");
    CHECK(text != NULL && strcmp(text, "hello") == 0);
    char *resolved = realpath("b.dat", NULL);
    CHECK(resolved != NULL && strcmp(resolved, GAME "/Sub/B.DAT") == 0);
    free(resolved);
    /* Relative paths that leave the mount reach libc as absolute paths. */
    errno = 0;
    CHECK(fopen("../../elsewhere.txt", "rb") == NULL && errno == ENOENT);
    CHECK(chdir(base) == 0);
    CHECK(getcwd(cwd, sizeof cwd) != NULL && strcmp(cwd, base) == 0);
    text = read_all("game/a.txt");
    CHECK(text != NULL && strcmp(text, "hello") == 0);

    /* Writing to the save folder: invisible until closed. */
    FILE *f = fopen(SAVE "/slot1.sav", "wb");
    CHECK(f != NULL);
    if (f != NULL) {
        fputs("saved", f);
        errno = 0;
        CHECK(stat(SAVE "/slot1.sav", &info) == -1 && errno == ENOENT);
        CHECK(fclose(f) == 0);
    }
    snprintf(path, sizeof path, "%s/slot1.sav", save);
    text = read_all(path);
    CHECK(text != NULL && strcmp(text, "saved") == 0);
    CHECK(stat(SAVE "/slot1.sav", &info) == 0 && info.st_size == 5);

    /* Update in place keeps the bytes it does not touch; append appends. */
    f = fopen(SAVE "/OLD.SAV", "r+b");
    CHECK(f != NULL);
    if (f != NULL) {
        fseek(f, 2, SEEK_SET);
        fputs("XY", f);
        CHECK(fclose(f) == 0);
    }
    snprintf(path, sizeof path, "%s/old.sav", save);
    text = read_all(path);
    CHECK(text != NULL && strcmp(text, "abXYef") == 0);
    f = fopen(SAVE "/old.sav", "ab");
    CHECK(f != NULL);
    if (f != NULL) {
        fputs("!", f);
        CHECK(fclose(f) == 0);
    }
    text = read_all(path);
    CHECK(text != NULL && strcmp(text, "abXYef!") == 0);

    /* A failed buffered flush must not replace an existing save. */
    vfs_test_fail_next_write();
    f = fopen(SAVE "/old.sav", "wb");
    CHECK(f != NULL);
    if (f != NULL) {
        char buffer[1024];
        CHECK(setvbuf(f, buffer, _IOFBF, sizeof buffer) == 0);
        CHECK(fputs("incomplete", f) >= 0);
        errno = 0;
        CHECK(fclose(f) == EOF && errno == ENOSPC);
    }
    text = read_all(SAVE "/old.sav");
    CHECK(text != NULL && strcmp(text, "abXYef!") == 0);
    /* ...and its stage is gone for real, not only hidden from the listing. */
    snprintf(path, sizeof path, "%s/old.sav", save);
    CHECK(!stage_left(path));

    /* A prior stdio write error remains a failed save even if fclose itself
       has no bytes left to flush. A newly staged save must stay invisible. */
    vfs_test_fail_next_write();
    f = fopen(SAVE "/failed.sav", "wb");
    CHECK(f != NULL);
    if (f != NULL) {
        CHECK(setvbuf(f, NULL, _IONBF, 0) == 0);
        CHECK(fputs("incomplete", f) == EOF && ferror(f));
        CHECK(fclose(f) == EOF);
    }
    errno = 0;
    CHECK(stat(SAVE "/failed.sav", &info) == -1 && errno == ENOENT);
    errno = 0;
    CHECK(stat(SAVE "/failed.sav.isolated-write", &info) == -1 && errno == ENOENT);
    snprintf(path, sizeof path, "%s/failed.sav", save);
    CHECK(!stage_left(path));
    /* Retrying the same staged path works normally. */
    f = fopen(SAVE "/failed.sav", "wb");
    CHECK(f != NULL);
    if (f != NULL) {
        CHECK(fputs("retried", f) >= 0);
        CHECK(fclose(f) == 0);
    }
    text = read_all(SAVE "/failed.sav");
    CHECK(text != NULL && strcmp(text, "retried") == 0);

    /* A descriptor closed by an unwrapped library must not commit a stage
       when the later wrapped close reports EBADF. */
    fd = open(SAVE "/raw-old.sav", O_WRONLY | O_TRUNC);
    CHECK(fd >= 0);
    if (fd >= 0) {
        CHECK(write(fd, "incomplete", 10) == 10);
        CHECK(__real_close(fd) == 0);
        errno = 0;
        CHECK(close(fd) == -1 && errno == EBADF);
    }
    text = read_all(SAVE "/raw-old.sav");
    CHECK(text != NULL && strcmp(text, "raw committed") == 0);
    snprintf(path, sizeof path, "%s/raw-old.sav", save);
    CHECK(!stage_left(path));

    /* A commit the broker refuses publishes nothing and leaves no stage; a retry lands. */
    vfs_test_fail_next_commit_in(1);
    f = fopen(SAVE "/commit-refused.sav", "wb");
    CHECK(f != NULL);
    if (f != NULL) {
        CHECK(fputs("refused", f) >= 0);
        errno = 0;
        CHECK(fclose(f) == EOF && errno == EIO);
    }
    snprintf(path, sizeof path, "%s/commit-refused.sav", save);
    errno = 0;
    CHECK(stat(path, &info) == -1 && errno == ENOENT);
    CHECK(!stage_left(path));
    fd = open(SAVE "/commit-refused.sav", O_WRONLY | O_CREAT | O_TRUNC, 0644);
    CHECK(fd >= 0);
    if (fd >= 0) {
        CHECK(write(fd, "landed", 6) == 6);
        CHECK(close(fd) == 0);
    }
    text = read_all(path);
    CHECK(text != NULL && strcmp(text, "landed") == 0);
    CHECK(!stage_left(path));
    fd = open(SAVE "/raw-old.sav", O_WRONLY | O_TRUNC);
    CHECK(fd >= 0);
    if (fd >= 0) {
        CHECK(write(fd, "retried raw", 11) == 11);
        CHECK(close(fd) == 0);
    }
    text = read_all(SAVE "/raw-old.sav");
    CHECK(text != NULL && strcmp(text, "retried raw") == 0);

    /* The broker has one staging file per canonical destination. A second
       writer (even through a case alias) must not truncate the first stage. */
    f = fopen(SAVE "/old.sav", "wb");
    CHECK(f != NULL);
    if (f != NULL) {
        CHECK(fputs("first writer", f) >= 0);
        errno = 0;
        FILE *second = fopen(SAVE "/OLD.SAV", "wb");
        CHECK(second == NULL && errno == EBUSY);
        if (second != NULL) (void) fclose(second);
        CHECK(fclose(f) == 0);
    }
    text = read_all(SAVE "/old.sav");
    CHECK(text != NULL && strcmp(text, "first writer") == 0);
    f = fopen(SAVE "/OLD.SAV", "wb");
    CHECK(f != NULL);
    if (f != NULL) {
        CHECK(fputs("next writer", f) >= 0);
        text = read_all(SAVE "/old.sav");
        CHECK(text != NULL && strcmp(text, "first writer") == 0);
        CHECK(fclose(f) == 0);
    }
    text = read_all(SAVE "/old.sav");
    CHECK(text != NULL && strcmp(text, "next writer") == 0);

    /* Case aliases of a not-yet-visible file cannot create two pending stages. */
    fd = open(SAVE "/NewSlot.sav", O_WRONLY | O_CREAT | O_TRUNC, 0644);
    CHECK(fd >= 0);
    if (fd >= 0) {
        CHECK(write(fd, "one stage", 9) == 9);
        errno = 0;
        int second = open(SAVE "/newslot.sav", O_WRONLY | O_CREAT | O_TRUNC, 0644);
        CHECK(second == -1 && errno == EBUSY);
        if (second >= 0) (void) close(second);
        CHECK(close(fd) == 0);
    }
    text = read_all(SAVE "/newslot.sav");
    CHECK(text != NULL && strcmp(text, "one stage") == 0);

    /* A failed underlying open must not leave a writer reservation. */
    snprintf(path, sizeof path, "%s/blocked.sav.isolated-write", save);
    CHECK(mkdir(path, 0755) == 0);
    errno = 0;
    CHECK(open(SAVE "/blocked.sav", O_WRONLY | O_CREAT | O_TRUNC, 0644) == -1 && errno == EISDIR);
    CHECK(rmdir(path) == 0);
    fd = open(SAVE "/blocked.sav", O_WRONLY | O_CREAT | O_TRUNC, 0644);
    CHECK(fd >= 0);
    if (fd >= 0) {
        CHECK(write(fd, "opened after failure", 20) == 20);
        CHECK(close(fd) == 0);
    }
    text = read_all(SAVE "/blocked.sav");
    CHECK(text != NULL && strcmp(text, "opened after failure") == 0);

    /* File-only writes must not stage or truncate through a directory request. */
    errno = 0;
    fd = open(SAVE "/DIRECTORY-FILE.SAV", O_WRONLY | O_DIRECTORY | O_TRUNC);
    CHECK(fd == -1 && errno == ENOTDIR);
    if (fd >= 0) CHECK(close(fd) == 0);
    text = read_all(SAVE "/directory-file.sav");
    CHECK(text != NULL && strcmp(text, "committed") == 0);
    errno = 0;
    fd = open(SAVE "/missing-directory", O_CREAT | O_DIRECTORY | O_RDWR, 0644);
    CHECK(fd == -1 && errno == EINVAL);
    if (fd >= 0) CHECK(close(fd) == 0);
    errno = 0;
    CHECK(stat(SAVE "/missing-directory", &info) == -1 && errno == ENOENT);
    errno = 0;
    fd = open(GAME "/a.txt", O_RDONLY | O_DIRECTORY);
    CHECK(fd == -1 && errno == ENOTDIR);
    if (fd >= 0) CHECK(close(fd) == 0);
    dir = opendir(SAVE);
    CHECK(dir != NULL);
    if (dir != NULL) CHECK(closedir(dir) == 0);

    /* open/close write, the replace-by-rename save pattern, directories. */
    fd = open(SAVE "/tmp.bin", O_WRONLY | O_CREAT | O_TRUNC, 0644);
    CHECK(fd >= 0);
    if (fd >= 0) {
        CHECK(write(fd, "new", 3) == 3);
        CHECK(close(fd) == 0);
    }
    CHECK(rename(SAVE "/tmp.bin", SAVE "/slot1.sav") == 0);
    snprintf(path, sizeof path, "%s/slot1.sav", save);
    text = read_all(path);
    CHECK(text != NULL && strcmp(text, "new") == 0);
    errno = 0;
    CHECK(stat(SAVE "/tmp.bin", &info) == -1 && errno == ENOENT);
    CHECK(mkdir(SAVE "/Profiles", 0755) == 0);
    errno = 0;
    CHECK(mkdir(SAVE "/profiles", 0755) == -1 && errno == EEXIST);
    f = fopen(SAVE "/Profiles/p.cfg", "w");
    CHECK(f != NULL);
    if (f != NULL) fclose(f);
    errno = 0;
    CHECK(rmdir(SAVE "/Profiles") == -1 && errno == ENOTEMPTY);
    CHECK(unlink(SAVE "/Profiles/p.cfg") == 0);
    CHECK(rmdir(SAVE "/Profiles") == 0);
    errno = 0;
    CHECK(stat(SAVE "/Profiles", &info) == -1 && errno == ENOENT);
    errno = 0;
    CHECK(rename(SAVE "/slot1.sav", GAME "/slot1.sav") == -1 && errno == EXDEV);
    errno = 0;
    CHECK(fopen(SAVE "/nofolder/x.sav", "wb") == NULL && errno == ENOENT);
    CHECK(remove(SAVE "/slot1.sav") == 0);

    /* Paths outside both mounts are libc's. */
    snprintf(path, sizeof path, "%s/outside.txt", base);
    write_real(path, "plain");
    text = read_all(path);
    CHECK(text != NULL && strcmp(text, "plain") == 0);

    concurrent_sessions(base);

    /* exit() from an engine thread ends that thread and tells the host; the process goes on. */
    vfs_test_watch_exit();
    pthread_t quitter;
    CHECK(pthread_create(&quitter, NULL, engine_thread_that_quits, NULL) == 0);
    CHECK(pthread_join(quitter, NULL) == 0);
    CHECK(vfs_test_exit_status() == 7);

    if (g_failures == 0) printf("isolated_vfs: all checks passed\n");
    return g_failures == 0 ? 0 : 1;
}
