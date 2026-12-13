from __future__ import annotations

import ctypes
import logging
import sys
import uuid
from dataclasses import dataclass

logger = logging.getLogger(__name__)

IS_WINDOWS = sys.platform == "win32"

# COM constants
CLSCTX_ALL = 0x17
COINIT_MULTITHREADED = 0x0
RPC_E_CHANGED_MODE = -2147417850  # 0x80010106
STGM_READ = 0
E_RENDER = 0
DEVICE_STATE_ACTIVE = 1
VT_LPWSTR = 31

# ERole values
ROLE_CONSOLE = 0
ROLE_MULTIMEDIA = 1
ROLE_COMMUNICATIONS = 2


@dataclass(frozen=True)
class RenderEndpoint:
    device_id: str
    friendly_name: str
    is_default: bool = False


class _GUID(ctypes.Structure):
    _fields_ = [
        ("Data1", ctypes.c_uint32),
        ("Data2", ctypes.c_uint16),
        ("Data3", ctypes.c_uint16),
        ("Data4", ctypes.c_ubyte * 8),
    ]

    @classmethod
    def from_str(cls, text: str) -> _GUID:
        u = uuid.UUID(text)
        g = cls()
        g.Data1 = u.time_low
        g.Data2 = u.time_mid
        g.Data3 = u.time_hi_version
        for i, b in enumerate(u.bytes[8:]):
            g.Data4[i] = b
        return g


class _PROPERTYKEY(ctypes.Structure):
    _fields_ = [
        ("fmtid", _GUID),
        ("pid", ctypes.c_uint32),
    ]


class _PROPVARIANT(ctypes.Structure):
    _fields_ = [
        ("vt", ctypes.c_uint16),
        ("wReserved1", ctypes.c_uint16),
        ("wReserved2", ctypes.c_uint16),
        ("wReserved3", ctypes.c_uint16),
        ("ptr", ctypes.c_void_p),
        ("extra", ctypes.c_void_p),
    ]


CLSID_MMDeviceEnumerator = _GUID.from_str("{BCDE0395-E52F-467C-8E3D-C4579291692E}")
IID_IMMDeviceEnumerator = _GUID.from_str("{A95664D2-9614-4F35-A746-DE8DB63617E6}")

CLSID_PolicyConfigClient = _GUID.from_str("{870af99c-171d-4f9e-af0d-e63df40c2bc9}")
IID_IPolicyConfig = _GUID.from_str("{f8679f50-850a-41cf-9c72-430f290290c8}")
IID_IPolicyConfigVista = _GUID.from_str("{568b9108-44bf-40b4-9006-86afe5b5a620}")

PKEY_Device_FriendlyName = _PROPERTYKEY(
    _GUID.from_str("{a45c254e-df1c-4efd-8020-67d146a850e0}"),
    14,
)


def _vtable_fn(com_ptr: ctypes.c_void_p, index: int, restype, *argtypes):
    vtable = ctypes.cast(com_ptr, ctypes.POINTER(ctypes.POINTER(ctypes.c_void_p))).contents
    fn_type = ctypes.WINFUNCTYPE(restype, ctypes.c_void_p, *argtypes)
    return fn_type(vtable[index])


def _com_release(com_ptr: ctypes.c_void_p | None) -> None:
    if com_ptr and com_ptr.value:
        try:
            release = _vtable_fn(com_ptr, 2, ctypes.c_uint32)
            release(com_ptr)
        except Exception:
            pass


class _ComScope:
    """Safely initializes COM on the current thread without conflicting with STA GUI threads."""

    def __init__(self) -> None:
        self._should_uninit = False

    def __enter__(self) -> _ComScope:
        if not IS_WINDOWS:
            return self
        hr = ctypes.windll.ole32.CoInitializeEx(None, COINIT_MULTITHREADED)
        # S_OK (0) or S_FALSE (1) means we initialized COM and should pair with CoUninitialize
        if hr in (0, 1):
            self._should_uninit = True
        elif hr != RPC_E_CHANGED_MODE:
            logger.debug("CoInitializeEx returned hr=0x%08X", hr & 0xFFFFFFFF)
        return self

    def __exit__(self, exc_type, exc, tb) -> None:
        if self._should_uninit and IS_WINDOWS:
            try:
                ctypes.windll.ole32.CoUninitialize()
            except Exception:
                pass


def _read_endpoint_info(device_ptr: ctypes.c_void_p) -> tuple[str, str] | None:
    ole32 = ctypes.windll.ole32
    ole32.CoTaskMemFree.argtypes = [ctypes.c_void_p]
    ole32.PropVariantClear.argtypes = [ctypes.POINTER(_PROPVARIANT)]

    # IMMDevice::GetId (vtable index 5)
    raw_id = ctypes.c_void_p()
    get_id = _vtable_fn(device_ptr, 5, ctypes.c_long, ctypes.POINTER(ctypes.c_void_p))
    if get_id(device_ptr, ctypes.byref(raw_id)) != 0 or not raw_id.value:
        return None
    try:
        device_id = ctypes.wstring_at(raw_id.value)
    finally:
        ole32.CoTaskMemFree(raw_id)

    # IMMDevice::OpenPropertyStore (vtable index 4)
    prop_store = ctypes.c_void_p()
    open_ps = _vtable_fn(
        device_ptr, 4, ctypes.c_long, ctypes.c_uint32, ctypes.POINTER(ctypes.c_void_p)
    )
    friendly_name = ""
    if open_ps(device_ptr, STGM_READ, ctypes.byref(prop_store)) == 0 and prop_store.value:
        try:
            pv = _PROPVARIANT()
            get_val = _vtable_fn(
                prop_store,
                5,
                ctypes.c_long,
                ctypes.POINTER(_PROPERTYKEY),
                ctypes.POINTER(_PROPVARIANT),
            )
            if get_val(prop_store, ctypes.byref(PKEY_Device_FriendlyName), ctypes.byref(pv)) == 0:
                try:
                    if pv.vt == VT_LPWSTR and pv.ptr:
                        friendly_name = ctypes.wstring_at(pv.ptr)
                finally:
                    ole32.PropVariantClear(ctypes.byref(pv))
        finally:
            _com_release(prop_store)
    return device_id, friendly_name


def _create_mm_enumerator() -> ctypes.c_void_p | None:
    ole32 = ctypes.windll.ole32
    enum_ptr = ctypes.c_void_p()
    hr = ole32.CoCreateInstance(
        ctypes.byref(CLSID_MMDeviceEnumerator),
        None,
        CLSCTX_ALL,
        ctypes.byref(IID_IMMDeviceEnumerator),
        ctypes.byref(enum_ptr),
    )
    if hr != 0 or not enum_ptr.value:
        return None
    return enum_ptr


def get_default_render_endpoint(role: int = ROLE_CONSOLE) -> RenderEndpoint | None:
    if not IS_WINDOWS:
        return None
    with _ComScope():
        enum_ptr = _create_mm_enumerator()
        if not enum_ptr:
            return None
        try:
            dev_ptr = ctypes.c_void_p()
            get_default = _vtable_fn(
                enum_ptr,
                4,
                ctypes.c_long,
                ctypes.c_uint32,
                ctypes.c_uint32,
                ctypes.POINTER(ctypes.c_void_p),
            )
            if get_default(enum_ptr, E_RENDER, role, ctypes.byref(dev_ptr)) != 0 or not dev_ptr.value:
                return None
            try:
                info = _read_endpoint_info(dev_ptr)
                if info is None:
                    return None
                return RenderEndpoint(device_id=info[0], friendly_name=info[1], is_default=True)
            finally:
                _com_release(dev_ptr)
        finally:
            _com_release(enum_ptr)


def get_default_render_endpoints_by_role() -> dict[int, RenderEndpoint]:
    """Snapshot each Windows audio role independently so restore never clobbers comms headset."""
    out: dict[int, RenderEndpoint] = {}
    for role in (ROLE_CONSOLE, ROLE_MULTIMEDIA, ROLE_COMMUNICATIONS):
        ep = get_default_render_endpoint(role=role)
        if ep is not None:
            out[role] = ep
    return out


def list_render_endpoints() -> list[RenderEndpoint]:
    if not IS_WINDOWS:
        return []
    with _ComScope():
        enum_ptr = _create_mm_enumerator()
        if not enum_ptr:
            return []
        try:
            default_id = ""
            def_ptr = ctypes.c_void_p()
            get_default = _vtable_fn(
                enum_ptr,
                4,
                ctypes.c_long,
                ctypes.c_uint32,
                ctypes.c_uint32,
                ctypes.POINTER(ctypes.c_void_p),
            )
            if get_default(enum_ptr, E_RENDER, ROLE_CONSOLE, ctypes.byref(def_ptr)) == 0 and def_ptr.value:
                try:
                    info = _read_endpoint_info(def_ptr)
                    if info is not None:
                        default_id = info[0]
                finally:
                    _com_release(def_ptr)

            coll_ptr = ctypes.c_void_p()
            enum_endpoints = _vtable_fn(
                enum_ptr,
                3,
                ctypes.c_long,
                ctypes.c_uint32,
                ctypes.c_uint32,
                ctypes.POINTER(ctypes.c_void_p),
            )
            if enum_endpoints(enum_ptr, E_RENDER, DEVICE_STATE_ACTIVE, ctypes.byref(coll_ptr)) != 0 or not coll_ptr.value:
                return []
            try:
                count = ctypes.c_uint32(0)
                get_count = _vtable_fn(coll_ptr, 3, ctypes.c_long, ctypes.POINTER(ctypes.c_uint32))
                if get_count(coll_ptr, ctypes.byref(count)) != 0:
                    return []
                get_item = _vtable_fn(
                    coll_ptr, 4, ctypes.c_long, ctypes.c_uint32, ctypes.POINTER(ctypes.c_void_p)
                )
                results: list[RenderEndpoint] = []
                for idx in range(count.value):
                    item_ptr = ctypes.c_void_p()
                    if get_item(coll_ptr, idx, ctypes.byref(item_ptr)) == 0 and item_ptr.value:
                        try:
                            info = _read_endpoint_info(item_ptr)
                            if info is not None:
                                results.append(
                                    RenderEndpoint(
                                        device_id=info[0],
                                        friendly_name=info[1],
                                        is_default=(info[0] == default_id),
                                    )
                                )
                        finally:
                            _com_release(item_ptr)
                return results
            finally:
                _com_release(coll_ptr)
        finally:
            _com_release(enum_ptr)


def normalize_endpoint_name(name: str) -> str:
    """Strip WASAPI '[Loopback]' suffix and normalize for cross-API device matching."""
    cleaned = (name or "").strip()
    low = cleaned.lower()
    if low.endswith("[loopback]"):
        cleaned = cleaned[: -len("[loopback]")].strip()
    return cleaned.lower()


def find_render_endpoint_by_name(target_name: str) -> RenderEndpoint | None:
    norm_target = normalize_endpoint_name(target_name)
    if not norm_target:
        return None
    endpoints = list_render_endpoints()
    for ep in endpoints:
        if normalize_endpoint_name(ep.friendly_name) == norm_target:
            return ep
    for ep in endpoints:
        ep_norm = normalize_endpoint_name(ep.friendly_name)
        if norm_target in ep_norm or ep_norm in norm_target:
            return ep
    return None


def set_default_render_endpoint(
    device_id: str,
    roles: tuple[int, ...] = (ROLE_CONSOLE, ROLE_MULTIMEDIA),
) -> bool:
    """Switch Windows default playback device for specified roles (leaves communications intact by default)."""
    if not IS_WINDOWS or not device_id:
        return False
    ole32 = ctypes.windll.ole32
    with _ComScope():
        for iid, vtable_idx in ((IID_IPolicyConfig, 13), (IID_IPolicyConfigVista, 12)):
            policy_ptr = ctypes.c_void_p()
            hr = ole32.CoCreateInstance(
                ctypes.byref(CLSID_PolicyConfigClient),
                None,
                CLSCTX_ALL,
                ctypes.byref(iid),
                ctypes.byref(policy_ptr),
            )
            if hr != 0 or not policy_ptr.value:
                continue
            try:
                set_default = _vtable_fn(
                    policy_ptr, vtable_idx, ctypes.c_long, ctypes.c_wchar_p, ctypes.c_uint32
                )
                ok_any = False
                for role in roles:
                    res = set_default(policy_ptr, device_id, role)
                    if res == 0:
                        ok_any = True
                if ok_any:
                    return True
            except Exception as exc:
                logger.debug("IPolicyConfig SetDefaultEndpoint failed: %s", exc)
            finally:
                _com_release(policy_ptr)
    return False


def restore_default_render_endpoints(saved_by_role: dict[int, RenderEndpoint]) -> bool:
    ok_any = False
    for role, ep in saved_by_role.items():
        if set_default_render_endpoint(ep.device_id, roles=(role,)):
            ok_any = True
    return ok_any
