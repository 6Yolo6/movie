"""Bounded crash recovery for the existing Windows MySQL service; no DB changes."""
import contextlib
import ctypes
from ctypes import wintypes as wt
import json
import os
from pathlib import Path


SERVICE = "MySQL"
POLICY = {"resetSeconds": 86400, "rebootMessage": None, "command": None,
          "actions": [{"type": 1, "delayMs": 30000}, {"type": 1, "delayMs": 60000},
                      {"type": 0, "delayMs": 0}]}


class Action(ctypes.Structure):
    _fields_ = [("kind", wt.DWORD), ("delay", wt.DWORD)]


class FailureActions(ctypes.Structure):
    _fields_ = [("reset", wt.DWORD), ("reboot", wt.LPWSTR), ("command", wt.LPWSTR),
                ("count", wt.DWORD), ("actions", ctypes.POINTER(Action))]


@contextlib.contextmanager
def service_handle(write=False):
    api = ctypes.WinDLL("advapi32", use_last_error=True)
    api.OpenSCManagerW.argtypes = [wt.LPCWSTR, wt.LPCWSTR, wt.DWORD]
    api.OpenSCManagerW.restype = wt.HANDLE
    api.OpenServiceW.argtypes = [wt.HANDLE, wt.LPCWSTR, wt.DWORD]
    api.OpenServiceW.restype = wt.HANDLE
    api.CloseServiceHandle.argtypes = [wt.HANDLE]
    api.CloseServiceHandle.restype = wt.BOOL
    api.QueryServiceConfig2W.argtypes = [wt.HANDLE, wt.DWORD, ctypes.c_void_p, wt.DWORD,
                                       ctypes.POINTER(wt.DWORD)]
    api.QueryServiceConfig2W.restype = wt.BOOL
    api.ChangeServiceConfig2W.argtypes = [wt.HANDLE, wt.DWORD, ctypes.c_void_p]
    api.ChangeServiceConfig2W.restype = wt.BOOL
    manager = api.OpenSCManagerW(None, None, 1)
    if not manager:
        raise OSError(ctypes.get_last_error(), "Cannot open service manager")
    handle = None
    try:
        # SERVICE_QUERY_CONFIG, and SERVICE_CHANGE_CONFIG | SERVICE_START when writing.
        handle = api.OpenServiceW(manager, SERVICE, 0x13 if write else 1)
        if not handle:
            raise OSError(ctypes.get_last_error(), "Cannot open reviewed MySQL service")
        yield api, handle
    finally:
        if handle:
            api.CloseServiceHandle(handle)
        api.CloseServiceHandle(manager)


def read_policy():
    with service_handle() as (api, handle):
        size = wt.DWORD()
        api.QueryServiceConfig2W(handle, 2, None, 0, ctypes.byref(size))
        if not size.value or size.value > 65536:
            raise RuntimeError("Invalid MySQL recovery configuration size")
        buffer = ctypes.create_string_buffer(size.value)
        if not api.QueryServiceConfig2W(handle, 2, buffer, size, ctypes.byref(size)):
            raise OSError(ctypes.get_last_error(), "Cannot query MySQL failure actions")
        value = ctypes.cast(buffer, ctypes.POINTER(FailureActions)).contents
        return {"resetSeconds": value.reset, "rebootMessage": value.reboot or None, "command": value.command or None,
                "actions": [{"type": value.actions[i].kind, "delayMs": value.actions[i].delay}
                            for i in range(value.count)]}


def write_policy(policy):
    actions = (Action * len(policy["actions"]))(*(Action(a["type"], a["delayMs"]) for a in policy["actions"]))
    # Empty strings explicitly remove a previously absent command/message on rollback.
    value = FailureActions(policy["resetSeconds"], policy["rebootMessage"] or "",
                           policy["command"] or "", len(actions), actions)
    with service_handle(write=True) as (api, handle):
        if not api.ChangeServiceConfig2W(handle, 2, ctypes.byref(value)):
            raise OSError(ctypes.get_last_error(), "Cannot set MySQL failure actions")


def ensure_policy(backup):
    current = read_policy()
    if current == POLICY:
        return
    if current["actions"] or current["command"] or current["rebootMessage"]:
        raise RuntimeError("Existing custom MySQL recovery policy requires review")
    backup = Path(backup)
    if not backup.exists():
        # Exclusive creation keeps the original policy through partial/repeated installs.
        with backup.open("x", encoding="utf-8") as stream:
            json.dump(current, stream, indent=2)
            stream.flush()
            os.fsync(stream.fileno())
    elif json.loads(backup.read_text("utf-8")) != current:
        raise RuntimeError("MySQL policy no longer matches the installation backup")
    write_policy(POLICY)
    if read_policy() != POLICY:
        raise RuntimeError("MySQL crash recovery readback failed")


def restore_policy(backup):
    if read_policy() != POLICY:
        raise RuntimeError("Later MySQL recovery policy changes prevent rollback")
    write_policy(json.loads(Path(backup).read_text("utf-8")))
