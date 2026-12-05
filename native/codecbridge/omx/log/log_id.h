/*
 * Build-time adapter: the NDK sysroot's android/log.h (included first by
 * log/log.h) already defines log_id_t, so the AOSP liblog enum must not be
 * repeated here. Only the ids missing from the NDK enum are provided as
 * macros for source compatibility with guest headers.
 */
#ifndef _LIBS_LOG_LOG_ID_H
#define _LIBS_LOG_LOG_ID_H

#include <android/log.h>

#ifndef LOG_ID_STATS
#define LOG_ID_STATS 5
#endif
#ifndef LOG_ID_SECURITY
#define LOG_ID_SECURITY 6
#endif
#ifndef LOG_ID_KERNEL
#define LOG_ID_KERNEL 7
#endif

#endif /* _LIBS_LOG_LOG_ID_H */
