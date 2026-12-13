#include <jni.h>
#include <string.h>
#include <stdlib.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/fs.h>
#include <android/log.h>

extern "C" {
#include "device.h"
#include "device_io.h"
#include "volume.h"
#include "dir.h"
#include "inode.h"
#include "attrib.h"
#include "unistr.h"
}

static JavaVM *g_jvm = nullptr;
static jobject g_disk_obj = nullptr;
static jmethodID g_read_mid = nullptr;
static jmethodID g_write_mid = nullptr;
static jlong g_part_offset = 0;
static jlong g_part_size = 0;
static ntfs_volume *g_vol = nullptr;

static JNIEnv *get_env() {
    JNIEnv *env = nullptr;
    if (g_jvm && g_jvm->GetEnv((void **)&env, JNI_VERSION_1_6) != JNI_OK) {
        g_jvm->AttachCurrentThread(&env, nullptr);
    }
    return env;
}

static int usb_open(struct ntfs_device *dev, int flags) {
    dev->d_state |= (1 << ND_Open);
    return 0;
}

static int usb_close(struct ntfs_device *dev) {
    dev->d_state &= ~(1 << ND_Open);
    return 0;
}

static s64 usb_seek(struct ntfs_device *dev, s64 offset, int whence) {
    s64 pos = (s64)(intptr_t)dev->d_private;
    if (whence == SEEK_SET) pos = offset;
    else if (whence == SEEK_CUR) pos += offset;
    else if (whence == SEEK_END) pos = g_part_size + offset;
    if (pos < 0) { errno = EINVAL; return -1; }
    dev->d_private = (void *)(intptr_t)pos;
    return pos;
}

static s64 usb_read(struct ntfs_device *dev, void *buf, s64 count) {
    s64 pos = (s64)(intptr_t)dev->d_private;
    if (count <= 0) return 0;
    JNIEnv *env = get_env();
    if (!env || !g_disk_obj) return -1;
    jbyteArray arr = env->NewByteArray((jsize)count);
    jint got = env->CallIntMethod(g_disk_obj, g_read_mid, g_part_offset + pos, (jint)count, arr);
    if (got > 0) {
        env->GetByteArrayRegion(arr, 0, got, (jbyte *)buf);
        dev->d_private = (void *)(intptr_t)(pos + got);
    }
    env->DeleteLocalRef(arr);
    return got;
}

static s64 usb_write(struct ntfs_device *dev, const void *buf, s64 count) {
    s64 pos = (s64)(intptr_t)dev->d_private;
    if (count <= 0) return 0;
    JNIEnv *env = get_env();
    if (!env || !g_disk_obj) return -1;
    jbyteArray arr = env->NewByteArray((jsize)count);
    env->SetByteArrayRegion(arr, 0, (jsize)count, (const jbyte *)buf);
    jint put = env->CallIntMethod(g_disk_obj, g_write_mid, g_part_offset + pos, (jint)count, arr);
    if (put > 0) dev->d_private = (void *)(intptr_t)(pos + put);
    env->DeleteLocalRef(arr);
    return put;
}

static s64 usb_pread(struct ntfs_device *dev, void *buf, s64 count, s64 offset) {
    if (usb_seek(dev, offset, SEEK_SET) < 0) return -1;
    return usb_read(dev, buf, count);
}

static s64 usb_pwrite(struct ntfs_device *dev, const void *buf, s64 count, s64 offset) {
    if (usb_seek(dev, offset, SEEK_SET) < 0) return -1;
    return usb_write(dev, buf, count);
}

static int usb_sync(struct ntfs_device *dev) { return 0; }
static int usb_stat(struct ntfs_device *dev, struct stat *buf) { memset(buf, 0, sizeof(*buf)); return 0; }
static int usb_ioctl(struct ntfs_device *dev, unsigned long request, void *argp) {
    if (request == BLKGETSIZE64 && argp) { *(u64 *)argp = (u64)g_part_size; return 0; }
    if (request == BLKSSZGET && argp) { *(int *)argp = 512; return 0; }
    errno = ENOTTY;
    return -1;
}

static struct ntfs_device_operations usb_ops = {
    .open = usb_open, .close = usb_close, .read = usb_read, .write = usb_write,
    .pread = usb_pread, .pwrite = usb_pwrite, .seek = usb_seek,
    .sync = usb_sync, .stat = usb_stat, .ioctl = usb_ioctl
};
static ntfs_inode *open_by_path(const char *path) {
    if (!g_vol) return nullptr;
    if (!path || strcmp(path, "/") == 0) return ntfs_inode_open(g_vol, FILE_root);
    return ntfs_pathname_to_inode(g_vol, nullptr, path);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_usbntfs_bridge_NtfsNative_nativeMount(JNIEnv *env, jobject thiz, jlong partOffset, jlong partSize) {
    if (g_vol) { ntfs_umount(g_vol, TRUE); g_vol = nullptr; }
    env->GetJavaVM(&g_jvm);
    if (g_disk_obj) env->DeleteGlobalRef(g_disk_obj);
    g_disk_obj = env->NewGlobalRef(thiz);
    jclass cls = env->GetObjectClass(thiz);
    g_read_mid = env->GetMethodID(cls, "readBytes", "(JI[B)I");
    g_write_mid = env->GetMethodID(cls, "writeBytes", "(JI[B)I");
    g_part_offset = partOffset;
    g_part_size = partSize;

    struct ntfs_device *dev = ntfs_device_alloc("usb0", 0, &usb_ops, nullptr);
    if (!dev) return JNI_FALSE;
    g_vol = ntfs_device_mount(dev, 0);
    return g_vol ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_usbntfs_bridge_NtfsNative_nativeUnmount(JNIEnv *env, jobject) {
    if (g_vol) { ntfs_umount(g_vol, TRUE); g_vol = nullptr; }
}

struct DirCtx { JNIEnv *env; jobject list; jmethodID addMid; };

static int filldir_cb(void *dirent, const ntfschar *name, const int name_len,
                      const int name_type, const s64 pos, const MFT_REF mref, const unsigned dt_type) {
    if (name_type == FILE_NAME_DOS) return 0;
    char *utf8 = nullptr;
    int len = ntfs_ucstombs(name, name_len, &utf8, 0);
    if (len > 0 && utf8) {
        if (utf8[0] != '$' && strcmp(utf8, ".") != 0 && strcmp(utf8, "..") != 0) {
            DirCtx *ctx = (DirCtx *)dirent;
            jstring jname = ctx->env->NewStringUTF(utf8);
            bool isDir = (dt_type == NTFS_DT_DIR);
            s64 sz = 0;
            ntfs_inode *ni = ntfs_inode_open(g_vol, MREF(mref));
            if (ni) { sz = ni->data_size; ntfs_inode_close(ni); }
            char buf[512];
            snprintf(buf, sizeof(buf), "%c|%lld|%s", isDir ? 'd' : 'f', (long long)sz, utf8);
            jstring entry = ctx->env->NewStringUTF(buf);
            ctx->env->CallBooleanMethod(ctx->list, ctx->addMid, entry);
            ctx->env->DeleteLocalRef(entry);
            ctx->env->DeleteLocalRef(jname);
        }
        free(utf8);
    }
    return 0;
}

extern "C" JNIEXPORT jobject JNICALL
Java_com_usbntfs_bridge_NtfsNative_nativeListDir(JNIEnv *env, jobject, jstring jpath) {
    jclass listCls = env->FindClass("java/util/ArrayList");
    jobject listObj = env->NewObject(listCls, env->GetMethodID(listCls, "<init>", "()V"));
    jmethodID addMid = env->GetMethodID(listCls, "add", "(Ljava/lang/Object;)Z");
    const char *path = env->GetStringUTFChars(jpath, nullptr);
    ntfs_inode *ni = open_by_path(path);
    env->ReleaseStringUTFChars(jpath, path);
    if (!ni) return listObj;
    s64 pos = 0;
    DirCtx ctx = { env, listObj, addMid };
    ntfs_readdir(ni, &pos, &ctx, filldir_cb);
    ntfs_inode_close(ni);
    return listObj;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_usbntfs_bridge_NtfsNative_nativeReadAt(JNIEnv *env, jobject, jstring jpath, jlong offset, jint size, jbyteArray dst) {
    const char *path = env->GetStringUTFChars(jpath, nullptr);
    ntfs_inode *ni = open_by_path(path);
    env->ReleaseStringUTFChars(jpath, path);
    if (!ni) return 0;
    ntfs_attr *na = ntfs_attr_open(ni, AT_DATA, AT_UNNAMED, 0);
    if (!na) { ntfs_inode_close(ni); return 0; }
    void *buf = malloc(size);
    s64 got = ntfs_attr_pread(na, offset, size, buf);
    if (got > 0) env->SetByteArrayRegion(dst, 0, (jsize)got, (const jbyte *)buf);
    free(buf);
    ntfs_attr_close(na);
    ntfs_inode_close(ni);
    return got > 0 ? (jint)got : 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_usbntfs_bridge_NtfsNative_nativeWriteAt(JNIEnv *env, jobject, jstring jpath, jlong offset, jint size, jbyteArray src) {
    const char *path = env->GetStringUTFChars(jpath, nullptr);
    ntfs_inode *ni = open_by_path(path);
    env->ReleaseStringUTFChars(jpath, path);
    if (!ni) return 0;
    ntfs_attr *na = ntfs_attr_open(ni, AT_DATA, AT_UNNAMED, 0);
    if (!na) { ntfs_inode_close(ni); return 0; }
    void *buf = malloc(size);
    env->GetByteArrayRegion(src, 0, size, (jbyte *)buf);
    s64 put = ntfs_attr_pwrite(na, offset, size, buf);
    free(buf);
    ntfs_attr_close(na);
    ntfs_inode_close(ni);
    return put > 0 ? (jint)put : 0;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_usbntfs_bridge_NtfsNative_nativeCreate(JNIEnv *env, jobject, jstring jparent, jstring jname, jboolean isDir) {
    const char *parent = env->GetStringUTFChars(jparent, nullptr);
    const char *name = env->GetStringUTFChars(jname, nullptr);
    ntfs_inode *dir_ni = open_by_path(parent);
    bool ok = false;
    if (dir_ni) {
        ntfschar *uname = nullptr;
        int ulen = ntfs_mbstoucs(name, &uname);
        if (ulen > 0 && uname) {
            ntfs_inode *created = ntfs_create(dir_ni, 0, uname, ulen, isDir ? S_IFDIR : S_IFREG);
            if (created) { ntfs_inode_close(created); ok = true; }
            free(uname);
        }
        ntfs_inode_close(dir_ni);
    }
    env->ReleaseStringUTFChars(jparent, parent);
    env->ReleaseStringUTFChars(jname, name);
    return ok ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_usbntfs_bridge_NtfsNative_nativeDelete(JNIEnv *env, jobject, jstring jparent, jstring jname, jstring jfull) {
    const char *parent = env->GetStringUTFChars(jparent, nullptr);
    const char *name = env->GetStringUTFChars(jname, nullptr);
    const char *full = env->GetStringUTFChars(jfull, nullptr);
    ntfs_inode *dir_ni = open_by_path(parent);
    ntfs_inode *target_ni = open_by_path(full);
    bool ok = false;
    if (dir_ni && target_ni) {
        ntfschar *uname = nullptr;
        int ulen = ntfs_mbstoucs(name, &uname);
        if (ulen > 0 && uname) {
            if (ntfs_delete(g_vol, full, target_ni, dir_ni, uname, ulen) == 0) {
                target_ni = nullptr;
                ok = true;
            }
            free(uname);
        }
    }
    if (target_ni) ntfs_inode_close(target_ni);
    if (dir_ni) ntfs_inode_close(dir_ni);
    env->ReleaseStringUTFChars(jparent, parent);
    env->ReleaseStringUTFChars(jname, name);
    env->ReleaseStringUTFChars(jfull, full);
    return ok ? JNI_TRUE : JNI_FALSE;
}
