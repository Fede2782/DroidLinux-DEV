# DroidLinux - Guest PipeWire Virtual Camera Daemon Makefile (Ubuntu 26.04 arm64).
CC ?= gcc
PKG_CONFIG ?= pkg-config
CFLAGS ?= -O2 -Wall -Wextra -Wno-unused-parameter
PW_CFLAGS := $(shell $(PKG_CONFIG) --cflags libpipewire-0.3)
PW_LIBS := $(shell $(PKG_CONFIG) --libs libpipewire-0.3)

all: droidlinux-camd

droidlinux-camd: droidlinux-camd.c ../../../app/src/main/cpp/camera/cam_proto.h
	$(CC) $(CFLAGS) $(PW_CFLAGS) -o $@ droidlinux-camd.c $(PW_LIBS)

clean:
	rm -f droidlinux-camd

.PHONY: all clean
