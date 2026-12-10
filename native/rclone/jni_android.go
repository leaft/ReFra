// SPDX-License-Identifier: Apache-2.0

package main

/*
#include <stdlib.h>
#include <stdint.h>
*/
import "C"
import "unsafe"

//export refraRcloneRequest
func refraRcloneRequest(input *C.char, length C.int, outputLength *C.int) unsafe.Pointer {
	result := handleRequest(C.GoBytes(unsafe.Pointer(input), length))
	*outputLength = C.int(len(result))
	return C.CBytes(result)
}

//export refraRcloneRead
func refraRcloneRead(id C.int64_t, dst *C.char, length C.int) C.int {
	return C.int(readStream(int64(id), unsafe.Slice((*byte)(unsafe.Pointer(dst)), int(length))))
}
