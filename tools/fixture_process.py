"""Pause and resume an owned subprocess in the disposable integration fixture."""

from contextlib import contextmanager
import os
import signal


@contextmanager
def suspend_fixture(process):
    if process.poll() is not None:
        raise RuntimeError("The fixture process exited before suspension")
    if os.name == "nt":
        with suspend_windows_fixture(process):
            yield
    else:
        process.send_signal(signal.SIGSTOP)
        try:
            yield
        finally:
            process.send_signal(signal.SIGCONT)


@contextmanager
def suspend_windows_fixture(process):
    import ctypes
    from ctypes import wintypes

    kernel = ctypes.WinDLL("kernel32", use_last_error=True)
    kernel.OpenProcess.argtypes = (wintypes.DWORD, wintypes.BOOL, wintypes.DWORD)
    kernel.OpenProcess.restype = wintypes.HANDLE
    kernel.CloseHandle.argtypes = (wintypes.HANDLE,)
    kernel.CloseHandle.restype = wintypes.BOOL
    native = ctypes.WinDLL("ntdll")
    suspend, resume = native.NtSuspendProcess, native.NtResumeProcess
    for action in (suspend, resume):
        action.argtypes = (wintypes.HANDLE,)
        action.restype = wintypes.LONG

    handle = kernel.OpenProcess(0x0800, False, process.pid)  # PROCESS_SUSPEND_RESUME
    if not handle:
        raise ctypes.WinError(ctypes.get_last_error())
    try:
        if (status := suspend(handle)) < 0:
            raise OSError(f"Could not suspend fixture process: NTSTATUS {status & 0xFFFFFFFF:08X}")
        try:
            yield
        finally:
            if process.poll() is None and (status := resume(handle)) < 0:
                raise OSError(f"Could not resume fixture process: NTSTATUS {status & 0xFFFFFFFF:08X}")
    finally:
        kernel.CloseHandle(handle)
