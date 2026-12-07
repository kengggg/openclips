"""Generate test vectors from openclips (the reference implementation) for the Kotlin port's unit tests."""

import json
import struct
import sys

from Crypto.PublicKey import ECC

from openclips import constants as C
from openclips import crypto, framing
from openclips import proto as P
from openclips.pb import pb_bytes, pb_packed_varints, pb_uint

HOST_D = 0x1F2E3D4C5B6A79881F2E3D4C5B6A79881F2E3D4C5B6A79881F2E3D4C5B6A7988
LENS_D = 0x0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF
host = ECC.construct(curve="P-256", d=HOST_D)
lens = ECC.construct(curve="P-256", d=LENS_D)
lens_pub = crypto.host_public_bytes(lens)
pk = crypto.derive_pairing_key(host, lens_pub)
app_nonce = bytes(range(16))
lens_nonce = bytes(range(100, 116))

sess = crypto.SecureSession(pk, app_nonce, lens_nonce)
req1 = framing.request_payload(C.RT_LIST_SESSIONS, P.build_list_sessions(0, 20), 7)
req2 = framing.request_payload(C.RT_KEEP_ALIVE, b"", 8)
enc1, enc2 = sess.encrypt(req1), sess.encrypt(req2)

lens_sess = crypto.SecureSession(pk, app_nonce, lens_nonce, role=crypto.ROLE_LENS)
csc_resp = pb_bytes(
    1, pb_bytes(2, pb_uint(1, 4)) + pb_bytes(9, pb_uint(1, 1)) + pb_bytes(1, pb_uint(1, 77) + pb_uint(2, 2))
)
lens_enc1 = lens_sess.encrypt(csc_resp)

SID = 1796653802671053000
ls_resp = pb_bytes(12, pb_uint(1, 1) + pb_bytes(2, struct.pack("<QQ", SID, SID + 5)) + pb_uint(3, 99)) + pb_uint(40, 7)
lm_resp = pb_bytes(
    13,
    pb_uint(1, 1)
    + pb_packed_varints(2, [2, 1, 3])
    + pb_uint(3, 1)
    + pb_packed_varints(5, [1796653900000, 1796653800000, 1796653950000])
    + pb_bytes(6, struct.pack("<3f", 0.9, 0.5, 0.25)),
) + pb_uint(40, 9)
wifi_resp = pb_bytes(
    10, pb_uint(1, 1) + pb_bytes(2, "Clips6013") + pb_bytes(3, "abcdEFGH12345678") + pb_bytes(4, C.HTTP_DEFAULT)
)

ls = P.parse_list_sessions(ls_resp)
lm = P.parse_list_moments(lm_resp, SID)
st = P.parse_state(csc_resp)


def h(b):
    return b.hex()


out = {
    "host_d": format(HOST_D, "064x"),
    "host_pub64": h(crypto.host_public_bytes(host)),
    "lens_pub64": h(lens_pub),
    "pairing_key": h(pk),
    "app_nonce": h(app_nonce),
    "lens_nonce": h(lens_nonce),
    "keys48": h(crypto.derive_keys48(pk, app_nonce, lens_nonce)),
    "app_proof": h(crypto.app_proof(pk, app_nonce, lens_nonce)),
    "lens_proof": h(crypto.lens_proof(pk, app_nonce, lens_nonce)),
    "req1": h(req1),
    "req2": h(req2),
    "enc1": h(enc1),
    "enc2": h(enc2),
    "frame1": h(framing.bqs_frame(enc1)),
    "lens_plain1": h(csc_resp),
    "lens_enc1": h(lens_enc1),
    "state": {
        "system_state": st.system_state,
        "cover_open": st.cover_open,
        "battery_pct": st.battery_pct,
        "charge_state": st.charge_state,
    },
    "builders": {
        "public_query_123": h(P.build_public_query(123)),
        "initiate_pairing": h(P.build_initiate_pairing(crypto.host_public_bytes(host), "openclips")),
        "isc": h(P.build_isc(app_nonce)),
        "csc": h(P.build_csc(crypto.app_proof(pk, app_nonce, lens_nonce), 1)),
        "private_query": h(P.build_private_query(1796653802671)),
        "set_update_required_false": h(P.build_set_update_required(False)),
        "active_user": h(P.build_active_user(1)),
        "initiate_wifi_paired": h(P.build_initiate_wifi_paired()),
        "list_sessions": h(P.build_list_sessions(0, 20)),
        "list_moments": h(P.build_list_moments(SID)),
        "fetch_moment": h(P.build_fetch_moment(SID, 3, C.RESOLUTION_FULL)),
        "delete_moments": h(P.build_delete_moments(SID, [1, 3, 200])),
    },
    "sid": str(SID),
    "ls_resp": h(ls_resp),
    "ls_ids": [str(x) for x in ls["session_ids"]],
    "ls_open": ls["open_session"],
    "lm_resp": h(lm_resp),
    "lm": [[m.moment_id, m.timestamp_ms, m.score] for m in lm["moments"]],
    "wifi_resp": h(wifi_resp),
    "wifi": P.parse_initiate_wifi(wifi_resp),
}
json.dump(out, open(sys.argv[1], "w"), indent=1)
print("wrote", sys.argv[1])
