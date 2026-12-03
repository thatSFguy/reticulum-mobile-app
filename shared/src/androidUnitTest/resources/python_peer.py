#!/usr/bin/env python
"""
Live interop helper. Reads JSON ops from stdin, writes JSON results to
stdout (one per line). Drives upstream RNS / LXMF directly so a Kotlin
test can exchange announce + opportunistic-LXMF bytes with the canonical
Python implementation without orchestrating rnsd.

Source: ported verbatim from
  reticulum-forwarding-service/tests/interop/python_peer.py
so we get the same op surface (init_rns, make_identity, build_announce,
validate_announce, build_lxmf, decrypt_lxmf). Add new ops here for the
link-handshake and per-packet PROOF tests we layer on top.

Required: pip install rns lxmf

Operations:
  init_rns                                 - initialize a minimal RNS
                                              (call once at start)
  make_identity   label, [priv_hex]        - create or load an identity,
                                              return priv/pub/hash hex
  build_announce  label, full_name,        - produce signed announce wire
                  display_name              bytes; sets up a Destination
                                              with the dotted aspect
  validate_announce  wire_bytes_hex        - unpack + RNS.Identity.
                                              validate_announce; returns
                                              verified + dest_hash + the
                                              announcer's pub_hex
  build_lxmf      src_label, dst_label,    - LXMessage.pack + Token-
                  dst_full_name, title,     encrypt; returns ciphertext
                  content                   plus the opportunistic
                                              plaintext for inspection
  decrypt_lxmf    ciphertext_hex, dst_label,- decrypt with dst's identity,
                  dst_full_name             prepend dst_hash, unpack;
                                              returns verified + title +
                                              content
"""

from __future__ import annotations

import json
import os
import sys
import tempfile

import RNS
from RNS.vendor import umsgpack
import LXMF
from LXMF.LXMessage import LXMessage


_identities: dict[str, "RNS.Identity"] = {}
_destinations: dict[tuple[str, str, int], "RNS.Destination"] = {}
_initialized = False


def _init_rns():
    global _initialized
    if _initialized:
        return
    cfg_dir = tempfile.mkdtemp(prefix="rns-interop-")
    cfg_path = os.path.join(cfg_dir, "config")
    with open(cfg_path, "w", encoding="utf-8") as f:
        f.write("[reticulum]\nenable_transport = No\nshare_instance = No\n")
    RNS.Reticulum(configdir=cfg_dir, loglevel=0)
    _initialized = True


def _split_full_name(full_name: str):
    parts = full_name.split(".")
    if len(parts) < 2:
        raise ValueError("full_name must be dotted, e.g. lxmf.delivery")
    return parts[0], parts[1:]


def _get_or_make_dest(identity, full_name: str, direction: int):
    key = (identity.hash.hex(), full_name, direction)
    if key in _destinations:
        return _destinations[key]
    app_name, aspects = _split_full_name(full_name)
    dest = RNS.Destination(identity, direction, RNS.Destination.SINGLE, app_name, *aspects)
    _destinations[key] = dest
    return dest


# ---------------------------------------------------------------------------

def cmd_init_rns(_):
    _init_rns()
    return {"rns_version": RNS.__version__, "lxmf_version": LXMF.__version__}


def cmd_make_identity(args):
    _init_rns()
    label = args["label"]
    priv_hex = args.get("priv_hex")
    if priv_hex:
        identity = RNS.Identity.from_bytes(bytes.fromhex(priv_hex))
        if identity is None:
            raise ValueError("Identity.from_bytes returned None")
        _identities[label] = identity
    elif label in _identities:
        identity = _identities[label]
    else:
        identity = RNS.Identity()
        _identities[label] = identity
    return {
        "priv_hex": identity.get_private_key().hex(),
        "pub_hex": identity.get_public_key().hex(),
        "hash_hex": identity.hash.hex(),
    }


def cmd_dest_hash(args):
    _init_rns()
    identity = _identities[args["label"]]
    dest = _get_or_make_dest(identity, args["full_name"], RNS.Destination.IN)
    return {"dest_hash_hex": dest.hash.hex()}


def cmd_build_announce(args):
    _init_rns()
    identity = _identities[args["label"]]
    full_name = args["full_name"]
    display_name = args["display_name"].encode("utf-8")
    dest = _get_or_make_dest(identity, full_name, RNS.Destination.IN)

    app_data = umsgpack.packb([display_name, 0])
    pkt = dest.announce(app_data=app_data, send=False)
    pkt.pack()
    return {
        "wire_bytes_hex": pkt.raw.hex(),
        "dest_hash_hex": dest.hash.hex(),
    }


def cmd_validate_announce(args):
    _init_rns()
    raw = bytes.fromhex(args["wire_bytes_hex"])

    pkt = RNS.Packet(None, raw)
    pkt.raw = raw
    pkt.packed = True
    if not pkt.unpack():
        return {"verified": False, "error": "Packet.unpack returned False"}
    ok = bool(RNS.Identity.validate_announce(pkt))
    if not ok:
        return {"verified": False, "error": "validate_announce returned False"}

    cached = RNS.Identity.recall(pkt.destination_hash)
    pub_hex = cached.get_public_key().hex() if cached is not None else None
    return {
        "verified": True,
        "dest_hash_hex": pkt.destination_hash.hex(),
        "pub_hex": pub_hex,
    }


def cmd_build_lxmf(args):
    _init_rns()
    src = _identities[args["src_label"]]
    dst = _identities[args["dst_label"]]
    full_name = args["dst_full_name"]
    title = args["title"].encode("utf-8")
    content = args["content"].encode("utf-8")

    src_dest = _get_or_make_dest(src, full_name, RNS.Destination.IN)
    dst_dest_out = _get_or_make_dest(dst, full_name, RNS.Destination.OUT)

    lxm = LXMessage(
        destination=dst_dest_out,
        source=src_dest,
        content=content,
        title=title,
        fields={},
        desired_method=LXMessage.OPPORTUNISTIC,
    )
    lxm.pack()
    packed = lxm.packed
    opp_plaintext = packed[16:]  # strip leading dest_hash for opportunistic form
    ciphertext = dst_dest_out.encrypt(opp_plaintext)
    return {
        "ciphertext_hex": ciphertext.hex(),
        "opportunistic_plaintext_hex": opp_plaintext.hex(),
        "dst_dest_hash_hex": dst_dest_out.hash.hex(),
    }


def cmd_decrypt_lxmf(args):
    _init_rns()
    dst = _identities[args["dst_label"]]
    full_name = args["dst_full_name"]
    ciphertext = bytes.fromhex(args["ciphertext_hex"])

    dst_dest_in = _get_or_make_dest(dst, full_name, RNS.Destination.IN)
    plaintext = dst_dest_in.decrypt(ciphertext)
    if plaintext is None:
        return {"verified": False, "error": "Token.decrypt returned None"}

    full_lxmf = dst_dest_in.hash + plaintext
    parsed = LXMessage.unpack_from_bytes(full_lxmf)

    return {
        "verified": bool(parsed.signature_validated),
        "title": parsed.title_as_string(),
        "content": parsed.content_as_string(),
        "source_hash_hex": parsed.source_hash.hex(),
    }


def cmd_build_resource(args):
    """Drive upstream RNS's OWN Resource sender and hand back the hash
    material it derived.

    Exists to settle one question against the reference implementation
    rather than against our reading of it: what bytes does the
    RESOURCE_PRF proof cover when the resource carries metadata?

    SPEC §10.2 step 5 says "the caller's input, INCLUDING any metadata
    prefix from step 1", and `Resource.__init__` agrees —
    `if self.has_metadata: data = self.metadata + resource_data`, then
    `expected_proof = full_hash(data + hash)`. Our receiver strips the
    metadata in `assemble()`, so it must NOT hash what it returns.

    The link is stubbed: `Resource.__init__` touches only `encrypt`,
    `mdu`, `mtu`, `rtt` and `traffic_timeout_factor` on it, plus what
    `RNS.Packet` needs to pack a part. Identity encryption keeps the
    parts inspectable and does not affect any of the hashes below, all
    of which are taken over the pre-encryption body.
    """
    _init_rns()
    payload = bytes.fromhex(args["payload_hex"])
    name = args.get("metadata_name")

    class _StubLink:
        MDU = 464
        mdu = 464
        mtu = RNS.Reticulum.MTU
        rtt = 0.1
        traffic_timeout_factor = 6
        type = RNS.Destination.LINK
        attached_interface = None

        def __init__(self):
            self.hash = b"\x11" * 16
            self.link_id = self.hash

        def encrypt(self, d):
            return d

        def register_outgoing_resource(self, r):
            pass

    metadata = {"name": name.encode("utf-8")} if name is not None else None
    res = RNS.Resource(
        payload, _StubLink(), metadata=metadata,
        advertise=False, auto_compress=False,
    )

    return {
        "has_metadata": bool(res.has_metadata),
        # The 3-byte length prefix + msgpack dict RNS prepended, i.e.
        # exactly the bytes our `assemble()` must strip and must still
        # hash. Empty when no metadata was requested.
        "metadata_prefix_hex": (res.metadata or b"").hex(),
        "random_hash_hex": res.random_hash.hex(),
        "hash_hex": res.hash.hex(),
        "expected_proof_hex": res.expected_proof.hex(),
        "total_parts": int(res.total_parts),
    }


def cmd_validate_path_request(args):
    """SPEC §7.1/§7.2.1: parse a path-request payload the way RNS ≥ 1.6
    does and check its stamp with upstream's own validator."""
    _init_rns()
    data = bytes.fromhex(args["payload_hex"])
    parsed = RNS.Transport.parse_path_request(data)
    if parsed is None:
        return {"verified": False, "error": "parse_path_request returned None"}
    dest, tid, tag, ext = parsed
    if ext is None or len(ext) != 2 + RNS.Identity.STAMPLENGTH or ext[0] != RNS.Identity.EXTPAYLOADMARKER:
        return {"verified": False, "error": f"no stamp extension (len {len(data)})"}
    ok = RNS.Transport.validate_pr_stamp(ext[2:], dest, tag)
    return {"verified": bool(ok), "dest_hash_hex": dest.hex(), "length": len(data)}


def cmd_validate_link_request_stamp(args):
    """SPEC §6.1.1: the check RNS.Link.validate_request runs with
    LR_STAMPS_ENFORCED (RNS/Link.py:189-198)."""
    _init_rns()
    from RNS.Stamps import stamp_valid
    data = bytes.fromhex(args["payload_hex"])
    owner_hash = bytes.fromhex(args["dest_hash_hex"])
    peer_pub_bytes = data[:RNS.Link.ECPUBSIZE//2]
    peer_sig_pub_bytes = data[RNS.Link.ECPUBSIZE//2:RNS.Link.ECPUBSIZE]
    ok = stamp_valid(peer_pub_bytes, float(args["cost"]), owner_hash + peer_sig_pub_bytes)
    return {"verified": bool(ok)}


def cmd_lxmf_stamp_value(args):
    """SPEC §5.7.2: score an LXMF message stamp the way LXMF 1.3.2's
    LXMessage.validate_stamp does, over both workblock forms."""
    from LXMF import LXStamper
    message_id = bytes.fromhex(args["message_id_hex"])
    stamp = bytes.fromhex(args["stamp_hex"])
    ne = LXStamper.stamp_workblock(message_id, no_expand=True)
    ex = LXStamper.stamp_workblock(message_id, expand_rounds=LXStamper.WORKBLOCK_EXPAND_ROUNDS_LEGACY)
    return {
        "non_expanded": LXStamper.stamp_value(ne, stamp),
        "expanded": LXStamper.stamp_value(ex, stamp),
    }


HANDLERS = {
    "lxmf_stamp_value":   cmd_lxmf_stamp_value,
    "validate_path_request": cmd_validate_path_request,
    "validate_link_request_stamp": cmd_validate_link_request_stamp,
    "init_rns":           cmd_init_rns,
    "make_identity":      cmd_make_identity,
    "dest_hash":          cmd_dest_hash,
    "build_announce":     cmd_build_announce,
    "validate_announce":  cmd_validate_announce,
    "build_lxmf":         cmd_build_lxmf,
    "decrypt_lxmf":       cmd_decrypt_lxmf,
    "build_resource":     cmd_build_resource,
}


def main():
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            msg = json.loads(line)
            op = msg["op"]
            handler = HANDLERS.get(op)
            if handler is None:
                resp = {"ok": False, "error": f"unknown op {op!r}"}
            else:
                result = handler(msg)
                resp = {"ok": True, **result}
        except Exception as e:
            resp = {"ok": False, "error": f"{type(e).__name__}: {e}"}
        sys.stdout.write(json.dumps(resp) + "\n")
        sys.stdout.flush()


if __name__ == "__main__":
    main()
