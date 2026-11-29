#include <sys/types.h>
#include <sys/stat.h>
#include <errno.h>
#include <stdio.h>
#include <unistd.h>
#include <string.h>
#include <dirent.h>
#include <stdlib.h>


dev_t dev;
static const int sep = 0;

struct Entity {
  long long sizeInBlocks;
  long long sizeInBytes;
  const char *name;
  struct Entity *next;
  char isdir;
};

void scan_dir(const char *path, struct Entity *entity);

const char *getName(const char *path) {
  return strrchr(path, '/') + 1;
}

int nfiles = 0;

void dump_file(struct Entity *entity) {
  if (entity->isdir) {
    putchar('D');
  } else {
    putchar('F');
  }
  printf("%s", entity->name);
  putchar(sep);
  printf("%lld", entity->sizeInBlocks);
  putchar(sep);
  printf("%lld", entity->sizeInBytes);
  putchar(sep);
  nfiles++;
  if (nfiles % 10 == 0) fflush(stdout);
}

void dump(char type) {
  putchar(type);
}

const char *get_error() {
  switch(errno) {
    case EACCES:
      return "%c%s <No access>";
    case ENOENT:
    case ENOTDIR:
      return "%c%s <deleted>";
    default:
      return "%c%s <error>";
  }
}

void dump_error(char type, const char *path,
    long long sizeInBlocks, long long sizeInBytes) {
  printf(get_error(), type, getName(path));
  putchar(sep);
  printf("%lld", sizeInBlocks);
  putchar(sep);
  printf("%lld", sizeInBytes);
  putchar(sep);
}

struct Entity *make_entity_internal(
    const char *path,
    struct stat *stbuf) {
  struct Entity *e = malloc(sizeof(struct Entity));
  e->name = strdup(getName(path));
  e->sizeInBlocks = stbuf->st_blocks;
  e->sizeInBytes = stbuf->st_size;
  e->isdir = S_ISDIR(stbuf->st_mode);
  return e;
}

/*
 * Set of already-visited inodes (dev, ino), so the same data is counted only once —
 * the way du does it. Needed because:
 *  - bind mounts on the same filesystem pass the st_dev check above but expose the same
 *    tree twice (e.g. on Android /data/user/0 is a bind mount of /data/data);
 *  - hard-linked files (st_nlink > 1) appear under several names.
 * Every directory is recorded; regular files only when they have more than one link.
 * Open addressing, linear probing, grows at 50% load.
 */
struct InodeKey {
  dev_t dev;
  ino_t ino;
  char used;
};

static struct InodeKey *seen_tab = NULL;
static size_t seen_cap = 0;
static size_t seen_cnt = 0;

static size_t seen_hash(dev_t d, ino_t i) {
  unsigned long long h = (unsigned long long) i * 0x9E3779B97F4A7C15ULL;
  h ^= (unsigned long long) d * 0xC2B2AE3D27D4EB4FULL;
  h ^= h >> 31;
  return (size_t) h;
}

static void seen_put(struct InodeKey *tab, size_t cap, dev_t d, ino_t i) {
  size_t pos = seen_hash(d, i) & (cap - 1);
  while (tab[pos].used) pos = (pos + 1) & (cap - 1);
  tab[pos].dev = d;
  tab[pos].ino = i;
  tab[pos].used = 1;
}

/* Returns 1 if (d, i) was already recorded; otherwise records it and returns 0. */
static int seen_check_and_add(dev_t d, ino_t i) {
  if (seen_cap == 0 || (seen_cnt + 1) * 2 > seen_cap) {
    size_t ncap = seen_cap ? seen_cap * 2 : 4096;
    struct InodeKey *ntab = calloc(ncap, sizeof(struct InodeKey));
    if (ntab == NULL) return 0;  /* out of memory: just don't dedupe */
    for (size_t k = 0; k < seen_cap; k++) {
      if (seen_tab[k].used) seen_put(ntab, ncap, seen_tab[k].dev, seen_tab[k].ino);
    }
    free(seen_tab);
    seen_tab = ntab;
    seen_cap = ncap;
  }
  size_t pos = seen_hash(d, i) & (seen_cap - 1);
  while (seen_tab[pos].used) {
    if (seen_tab[pos].dev == d && seen_tab[pos].ino == i) return 1;
    pos = (pos + 1) & (seen_cap - 1);
  }
  seen_tab[pos].dev = d;
  seen_tab[pos].ino = i;
  seen_tab[pos].used = 1;
  seen_cnt++;
  return 0;
}

struct Entity *make_entity(const char *path) {
  struct stat stbuf;
  int res = lstat(path, &stbuf);
  if (res < 0) {
    return NULL;
  }
  if (stbuf.st_dev != dev) {
    return NULL;
  }
  if (S_ISDIR(stbuf.st_mode) || (S_ISREG(stbuf.st_mode) && stbuf.st_nlink > 1)) {
    if (seen_check_and_add(stbuf.st_dev, stbuf.st_ino)) {
      return NULL;  /* same directory / hard link already counted elsewhere */
    }
  }
  return make_entity_internal(path, &stbuf);
}

char *makePath(const char *base, const char *name) {
  int baseLen = strlen(base);
  int nameLen = strlen(name);
  char *res = (char*) malloc(baseLen + nameLen + 2);
  strncpy(res, base, baseLen);
  res[baseLen] = '/';
  strncpy(res + baseLen + 1, name, nameLen);
  res[baseLen + 1 + nameLen] = 0;
  return res;
}

void scan_dir(const char *path, struct Entity *dirEntity) {
  DIR *dir = opendir(path);
  struct Entity *e;
  struct Entity *curr;
  struct Entity *prev;
  struct Entity *first;
  struct Entity **last = &first;

  if (dir == NULL) {
    dump_error('D', path, dirEntity->sizeInBlocks,
        dirEntity->sizeInBytes);
    dump('Z');
    return;
  }
  dump_file(dirEntity);

  struct dirent *entity;
  while ((entity = readdir(dir)) != NULL) {
    if (entity->d_name[0] == 0 || (entity->d_name[0] == '.' && (
          entity->d_name[1] == 0 || (
            entity->d_name[1] == '.' && entity->d_name[2] == 0))
        )) continue;
    const char *entityPath = makePath(path, entity->d_name);
    struct Entity *e = make_entity(entityPath);
    free((void*)entityPath);
    if (e == NULL) continue;
    if (!e->isdir) {
      dump_file(e);
      free((void*)e->name);
      free(e);
      continue;
    }
    *last = e;
    last = &(e->next);
  }
  *last = NULL;

  closedir(dir);

  curr = first;

  while (curr != NULL) {
    const char *entityPath = makePath(path, curr->name);
    scan_dir(entityPath, curr);
    free((void*)entityPath);
    free((void*)curr->name);
    prev = curr;
    curr = curr->next;
    free(prev);
  }
  dump('Z');
}

void scan_tree(const char *path) {
  struct stat stbuf;
  int res = lstat(path, &stbuf);
  if (res == -1) {
    dump_error('D', path, 1, 0);
    dump('Z');
    return;
  }
  dev = stbuf.st_dev;
  seen_check_and_add(stbuf.st_dev, stbuf.st_ino);  /* the root itself */
  scan_dir(path, make_entity_internal(path, &stbuf));
}

int main(int argc, char **argv) {
  if (argv[1] == 0) {
    printf("Need directory argument\n");
    exit(1);
  }
  if (strchr(argv[1], '/') == NULL) {
    printf("Need absolute path\n");
    exit(1);
  }
  putchar(0);
  scan_tree(argv[1]);
}
