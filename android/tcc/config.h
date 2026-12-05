/* Minimal config.h for Android/arm64 (hand-written; TCC's configure normally generates this). */
#define TCC_VERSION "0.9.28"

/* 设备上没有 /usr/local，指到应用私有目录，实际不会用到系统头文件 */
#define CONFIG_TCCDIR "/data/local/tmp/tcc"
#define CONFIG_LDDIR "lib"

/* 不启用 backtrace / 静态链接，避免依赖 execinfo.h 与 libgcc */
#define CONFIG_TCC_BACKTRACE 0
#define CONFIG_TCC_STATIC 0

/* 系统头文件搜索路径：留空，脚本里不 include 系统头 */
#define CONFIG_TCC_SYSINCLUDEPATHS "{B}/include"

#define TCC_TARGET_ARM64 1
