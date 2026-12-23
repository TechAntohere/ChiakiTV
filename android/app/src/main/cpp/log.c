// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

#include "log.h"

#include <android/log.h>

#include <string.h>
#include <strings.h>
#include <stdlib.h>
#include <stdbool.h>
#include <errno.h>
#include <jni.h>

#include "chiaki-jni.h"

#define LOG_TAG "Chiaki"

/* REDACT-BEGIN */
/** Names whose value is a secret or an identity: testers post these logs. The library shouldn't print them; this hides
 *  the value if it does. */
static const char *const redact_names[] = {
	"bearer", "access_token", "refresh_token", "id_token", "npsso", "jsessionid", "skey", "customData1", "accountId",
	"RP-Registkey", "RegistKey", "RP-Key", "RP-Auth", "RP-Nonce", "PS4-RegistKey", "PS5-RegistKey", "deviceUniqueId", "duid"
};
/** Headers hidden to the end of the line. */
static const char *const redact_lines[] = { "authorization:", "cookie:" };

static bool redact_end(const char *p)
{
	if(*p == '\\')
		return p[1] != '/'; /* JSON writes the / of base64 as \/ */
	return !*p || strchr("\"',;&}] \t\r\n", *p);
}

/** NULL if there's nothing to hide, else a copy to free with the values replaced by ***. */
static char *redact(const char *msg)
{
	char *out = NULL;
	for(size_t pass=0; pass<2; pass++)
	{
		const char *const *names = pass == 0 ? redact_lines : redact_names;
		size_t count = pass == 0 ? sizeof(redact_lines) / sizeof(*redact_lines) : sizeof(redact_names) / sizeof(*redact_names);
		for(size_t i=0; i<count; i++)
		{
			size_t from = 0;
			const char *hit;
			while((hit = strcasestr((out ? out : msg) + from, names[i])))
			{
				size_t start = (size_t)(hit - (out ? out : msg)) + strlen(names[i]);
				if(!out && !(out = strdup(msg)))
					return NULL;
				char *v = out + start;
				if(pass == 0)
					while(*v == ' ')
						v++;
				else
					while(*v && strchr(" \t:=\"'\\", *v))
						v++;
				char *e = v;
				if(pass == 0)
					while(*e && *e != '\r' && *e != '\n')
						e++;
				else if(v != out + start) /* a separator followed the name: this is its value */
					while(!redact_end(e))
						e++;
				from = (size_t)(v - out);
				if(e - v > 3)
				{
					memcpy(v, "***", 3);
					memmove(v + 3, e, strlen(e) + 1);
					from += 3;
				}
			}
		}
	}
	return out;
}
/* REDACT-END */

void log_cb_android(ChiakiLogLevel level, const char *msg, void *user)
{
	int prio;
	switch(level)
	{
		case CHIAKI_LOG_DEBUG:
			prio = ANDROID_LOG_DEBUG;
			break;
		case CHIAKI_LOG_VERBOSE:
			prio = ANDROID_LOG_VERBOSE;
			break;
		case CHIAKI_LOG_INFO:
			prio = ANDROID_LOG_INFO;
			break;
		case CHIAKI_LOG_WARNING:
			prio = ANDROID_LOG_ERROR;
			break;
		case CHIAKI_LOG_ERROR:
			prio = ANDROID_LOG_ERROR;
			break;
		default:
			prio = ANDROID_LOG_INFO;
			break;
	}
	char *safe = redact(msg);
	__android_log_write(prio, LOG_TAG, safe ? safe : msg);
	free(safe);
}

static void log_cb_android_file(ChiakiLogLevel level, const char *msg, void *user)
{
	log_cb_android(level, msg, user);
	FILE *f = user;
	if(!f)
		return;
	switch(level)
	{
		case CHIAKI_LOG_DEBUG:
			fwrite("[D] ", 4, 1, f);
			break;
		case CHIAKI_LOG_VERBOSE:
			fwrite("[V] ", 4, 1, f);
			break;
		case CHIAKI_LOG_INFO:
			fwrite("[I] ", 4, 1, f);
			break;
		case CHIAKI_LOG_WARNING:
			fwrite("[W] ", 4, 1, f);
			break;
		case CHIAKI_LOG_ERROR:
			fwrite("[E] ", 4, 1, f);
			break;
		default:
			fwrite("[?] ", 4, 1, f);
			break;
	}
	char *safe = redact(msg);
	fwrite(safe ? safe : msg, strlen(safe ? safe : msg), 1, f);
	free(safe);
	fwrite("\n", 1, 1, f);
}

ChiakiErrorCode android_chiaki_file_log_init(ChiakiLog *log, uint32_t level, const char *file)
{
	chiaki_log_init(log, level, log_cb_android, NULL);
	if(file)
	{
		FILE *f = fopen(file, "w+");
		if(!f)
		{
			CHIAKI_LOGE(log, "Failed to open log file %s for writing: %s", file, strerror(errno));
			return CHIAKI_ERR_UNKNOWN;
		}
		else
		{
			log->user = f;
			log->cb = log_cb_android_file;
			CHIAKI_LOGI(log, "Logging to file %s", file);
		}
	}
	return CHIAKI_ERR_SUCCESS;
}

void android_chiaki_file_log_fini(ChiakiLog *log)
{
	if(log->user)
	{
		FILE *f = log->user;
		fclose(f);
		log->user = NULL;
	}
}



static void android_chiaki_log_cb(ChiakiLogLevel level, const char *msg, void *user)
{
	log_cb_android(level, msg, NULL);

	AndroidChiakiJNILog *log = user;
	JNIEnv *env = attach_thread_jni();
	if(!env)
		return;
	char *safe = redact(msg);
	E->CallVoidMethod(env, log->java_log, log->java_log_meth, (jint)level, jnistr_from_ascii(env, safe ? safe : msg));
	free(safe);
	(*global_vm)->DetachCurrentThread(global_vm);
}

void android_chiaki_jni_log_init(AndroidChiakiJNILog *log, JNIEnv *env, jobject java_log)
{
	log->java_log = E->NewGlobalRef(env, java_log);
	jclass log_class = E->GetObjectClass(env, log->java_log);
	log->java_log_meth = E->GetMethodID(env, log_class, "log", "(ILjava/lang/String;)V");
	log->log.level_mask = (uint32_t)E->GetIntField(env, log->java_log, E->GetFieldID(env, log_class, "levelMask", "I"));
	log->log.cb = android_chiaki_log_cb;
	log->log.user = log;
}

void android_chiaki_jni_log_fini(AndroidChiakiJNILog *log, JNIEnv *env)
{
	E->DeleteGlobalRef(env, log->java_log);
}