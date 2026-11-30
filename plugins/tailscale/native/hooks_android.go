// Part of MicMask (GPL-3.0, see LICENSE at the repository root). Links tailscale.com (BSD-3-Clause).

//go:build android

package main

/*
#include <stdlib.h>
extern char **environ;
static char *mm_env_at(int i) { return environ ? environ[i] : 0; }
*/
import "C"

import (
	"os"
	"strings"

	"tailscale.com/net/netmon"
)

// needDirEnv: Android app processes have no HOME / XDG dirs and cwd "/" (round 6).
const needDirEnv = true

// importCEnv copies the C environment into Go's (round 6). On Android a
// c-shared Go runtime starts from rt0_android_lib's empty envp, so variables
// the host process set with setenv (TS_LOGS_DIR, HOME, ...) are invisible to
// os.Getenv. Existing Go values win.
func importCEnv() {
	for i := 0; ; i++ {
		p := C.mm_env_at(C.int(i))
		if p == nil {
			return
		}
		if k, v, ok := strings.Cut(C.GoString(p), "="); ok && k != "" {
			if _, set := os.LookupEnv(k); !set {
				os.Setenv(k, v)
			}
		}
	}
}

func installPlatformHooks() {
	hookMu.Do(func() { netmon.RegisterInterfaceGetter(javaInterfaces) })
}
