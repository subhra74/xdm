# R8 rules for the app. kotlinx-serialization and OkHttp ship their own consumer rules.

# Torrent library (libxdmtorrent.so): JNI functions are bound by name, and the SAF upcalls are looked up by name
# and signature in TorrentFs.install().
-keepclasseswithmembernames class xdm.manager.torrent.NativeTorrent { native <methods>; }
-keep class xdm.android.torrent.TorrentFs {
    native <methods>;
    public static int open(byte[], int, boolean);
    public static long[] stat(byte[]);
    public static int mkdir(byte[]);
    public static int rename(byte[], byte[]);
    public static int remove(byte[], boolean);
}
