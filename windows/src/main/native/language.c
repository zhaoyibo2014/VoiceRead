#define WIN32_LEAN_AND_MEAN
#ifndef _WIN32_WINNT
#define _WIN32_WINNT 0x0A00
#endif
#include <windows.h>
#include <jni.h>

// Windows returns a double-NUL terminated list of BCP 47 language tags.
JNIEXPORT jstring JNICALL Java_com_voiceread_desktop_WindowsLanguage_preferredTags(
    JNIEnv *env, jobject self) {
    (void)self;
    ULONG count = 0, size = 0;
    if (!GetUserPreferredUILanguages(MUI_LANGUAGE_NAME, &count, NULL, &size) || size < 2) {
        return (*env)->NewStringUTF(env, "");
    }
    WCHAR *tags = HeapAlloc(GetProcessHeap(), 0, sizeof(WCHAR) * size);
    if (!tags) return (*env)->NewStringUTF(env, "");
    ULONG length = 0;
    if (GetUserPreferredUILanguages(MUI_LANGUAGE_NAME, &count, tags, &size)) {
        for (ULONG i = 0; i < size && count; ++i) {
            if (!tags[i] && --count == 0) break;
            tags[length++] = tags[i] ? tags[i] : L';';
        }
    }
    jstring result = (*env)->NewString(env, (const jchar *)tags, (jsize)length);
    HeapFree(GetProcessHeap(), 0, tags);
    return result;
}

// Inno stores a plain display name. Refresh only this installation's existing
// per-user entry when Windows has changed language, never a different install.
JNIEXPORT void JNICALL Java_com_voiceread_desktop_WindowsLanguage_refreshInstalledName(
    JNIEnv *env, jobject self, jstring name) {
    (void)self;
    WCHAR launcher[MAX_PATH], icon[MAX_PATH], current[64], title[64] = {0};
    DWORD length = GetModuleFileNameW(NULL, launcher, MAX_PATH);
    jsize chars = (*env)->GetStringLength(env, name);
    if (!length || length >= MAX_PATH || chars <= 0 || chars >= 64) return;
    (*env)->GetStringRegion(env, name, 0, chars, (jchar *)title);
    if ((*env)->ExceptionCheck(env)) return;

    HKEY key;
    if (RegOpenKeyExW(HKEY_CURRENT_USER,
        L"Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\VoiceRead.Windows_is1",
        0, KEY_QUERY_VALUE | KEY_SET_VALUE | KEY_WOW64_64KEY, &key) != ERROR_SUCCESS) return;
    DWORD iconSize = sizeof(icon), currentSize = sizeof(current);
    if (RegGetValueW(key, NULL, L"DisplayIcon", RRF_RT_REG_SZ, NULL, icon, &iconSize) == ERROR_SUCCESS &&
        lstrcmpiW(icon, launcher) == 0 &&
        RegGetValueW(key, NULL, L"DisplayName", RRF_RT_REG_SZ, NULL, current, &currentSize) == ERROR_SUCCESS &&
        lstrcmpW(current, title) != 0) {
        RegSetValueExW(key, L"DisplayName", 0, REG_SZ, (const BYTE *)title, (chars + 1) * sizeof(WCHAR));
    }
    RegCloseKey(key);
}
