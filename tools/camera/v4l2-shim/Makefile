# DroidLinux - Userspace V4L2 LD_PRELOAD Shim Makefile (Ubuntu 26.04 arm64).
CC ?= gcc
CFLAGS ?= -O2 -fPIC -Wall -Wextra -Wno-unused-parameter
LDFLAGS ?= -shared -Wl,-z,max-page-size=16384

all: libv4l2_droidlinux.so

libv4l2_droidlinux.so: libv4l2_droidlinux.c ../../../app/src/main/cpp/camera/cam_proto.h
	$(CC) $(CFLAGS) $(LDFLAGS) -o $@ libv4l2_droidlinux.c -ldl -lpthread

clean:
	rm -f libv4l2_droidlinux.so

.PHONY: all clean
