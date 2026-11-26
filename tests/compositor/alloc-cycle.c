// Device test: allocates, frees and reallocates N buffers through the allocator socket
// (KESTREL_ALLOC_SOCKET or argv[1]) and checks every reply. Keeps up to K buffers open at once,
// like a client with a swapchain, and touches each buffer's first page through its dma-buf.
//   alloc-cycle SOCKET [N=1000] [K=3]
#include <errno.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

struct req { uint32_t magic, version, width, height, format; };
struct rep { int32_t status; uint32_t stride; uint64_t size; } __attribute__((packed));

static int alloc_one(const char *path, uint32_t w, uint32_t h, int *dmabuf, struct rep *r) {
  int s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
  struct sockaddr_un a = {.sun_family = AF_UNIX};
  strncpy(a.sun_path, path, sizeof a.sun_path - 1);
  if (connect(s, (struct sockaddr *)&a, sizeof a)) { perror("connect"); exit(2); }
  struct req q = {0x41584e44, 1, w, h, 0x34325241};
  send(s, &q, sizeof q, MSG_NOSIGNAL);
  char ctl[CMSG_SPACE(sizeof(int))];
  struct iovec iov = {r, sizeof *r};
  struct msghdr m = {.msg_iov = &iov, .msg_iovlen = 1, .msg_control = ctl, .msg_controllen = sizeof ctl};
  if (recvmsg(s, &m, MSG_WAITALL | MSG_CMSG_CLOEXEC) != sizeof *r) { fprintf(stderr, "short reply\n"); exit(3); }
  struct cmsghdr *c = CMSG_FIRSTHDR(&m);
  *dmabuf = (c && c->cmsg_type == SCM_RIGHTS) ? *(int *)CMSG_DATA(c) : -1;
  return s;
}

int main(int argc, char **argv) {
  const char *path = argc > 1 ? argv[1] : getenv("KESTREL_ALLOC_SOCKET");
  int n = argc > 2 ? atoi(argv[2]) : 1000, k = argc > 3 ? atoi(argv[3]) : 3;
  int conns[16] = {0}, fds[16] = {0};
  int bad = 0;
  for (int i = 0; i < n; i++) {
    int slot = i % k;
    if (conns[slot]) { close(fds[slot]); close(conns[slot]); }
    int shapes = getenv("SHAPES") ? atoi(getenv("SHAPES")) : 7;
    uint32_t w = (i % 5 == 0) ? 1920 : 1280 + (i % shapes) * 16, h = 1080 + 68;
    struct rep r;
    conns[slot] = alloc_one(path, w, h, &fds[slot], &r);
    if (r.status != 0 || fds[slot] < 0 || r.stride < w * 4 || r.size < (uint64_t)r.stride * h) {
      fprintf(stderr, "bad reply %d: status %d stride %u size %llu fd %d\n", i, r.status, r.stride, (unsigned long long)r.size, fds[slot]);
      bad++; continue;
    }
    void *p = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_SHARED, fds[slot], 0);
    if (p != MAP_FAILED) { ((volatile uint32_t *)p)[0] = 0xff00ff00u; munmap(p, 4096); }
    if (i == 0) printf("first: %ux%u stride %u size %llu\n", w, h, r.stride, (unsigned long long)r.size);
  }
  for (int j = 0; j < k; j++) if (conns[j]) { close(fds[j]); close(conns[j]); }
  printf("%d buffers, %d bad\n", n, bad);
  return bad != 0;
}
