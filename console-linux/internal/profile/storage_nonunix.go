//go:build !unix

package profile

import "os"

// POSIX modes and user IDs do not represent Windows ACLs.
const readConfigFlags = 0

func checkDirPermissions(string, os.FileInfo, bool, bool) error { return nil }
func checkFilePermissions(string, os.FileInfo) error            { return nil }
func setFilePermissions(*os.File) error                         { return nil }
