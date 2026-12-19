#include <sys/prctl.h>
#include <unistd.h>
#include <stdio.h>

/*
 * proot 的前置：Android 把 App 进程设成 dumpable=0，且带 no_new_privs，
 * 导致 proot fork 出的 tracee 调 PTRACE_TRACEME 时被内核拒绝（EPERM）。
 * 这里改回 dumpable=1，放开 Yama 的 ptracer 限制，再 exec proot。
 *
 * 用法：libprootx.so <proot-path> [proot args...]
 */
int main(int argc, char **argv) {
    if (argc < 2) {
        fprintf(stderr, "usage: %s prog [args...]\n", argv[0]);
        return 2;
    }
    if (prctl(PR_SET_DUMPABLE, 1, 0, 0, 0) != 0) {
        perror("prctl(PR_SET_DUMPABLE)");
    }
    prctl(PR_SET_PTRACER, (unsigned long)-1, 0, 0, 0);
    execv(argv[1], &argv[1]);
    perror("execv");
    return 1;
}
