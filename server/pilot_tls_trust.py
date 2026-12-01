"""Offline TLS trust-path verification against operator-pinned HTTPS roots.

Uses the actual server SSLContext and the platform TLS implementation, not
a handcrafted certificate signature validator. No network, ambient trust
store, implicit roots from the presented chain, AIA fetch or revocation check.
"""
import ssl


def verify_server_trust(server_context, authority, roots):
    """Complete a bounded in-memory handshake using only explicit CA bytes.

    Hostname/SAN and certificate date screening of the pinned presented bytes
    is a separate mandatory bootstrap step. This verifies the actual keypair,
    path and TLS server purpose through OpenSSL. Trust-anchor provenance,
    revocation and the real Android client's trust store remain external gates.
    """
    if (not isinstance(server_context, ssl.SSLContext) or
            server_context.protocol != ssl.PROTOCOL_TLS_SERVER or
            type(authority) is not str or not authority or
            type(roots) is not bytes or not 0 < len(roots) <= 131072):
        raise ValueError('invalid trust configuration')
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.verify_mode = ssl.CERT_REQUIRED
    context.check_hostname = True
    context.hostname_checks_common_name = False
    context.load_verify_locations(cadata=roots.decode('ascii'))
    if context.cert_store_stats()['x509_ca'] < 1:
        raise ValueError('HTTPS CA required')
    context.set_alpn_protocols(['http/1.1'])
    client_in, client_out = ssl.MemoryBIO(), ssl.MemoryBIO()
    server_in, server_out = ssl.MemoryBIO(), ssl.MemoryBIO()
    client = context.wrap_bio(client_in, client_out, server_hostname=authority)
    server = server_context.wrap_bio(server_in, server_out, server_side=True)
    client_done = server_done = False
    transferred = 0
    for _ in range(64):
        if not client_done:
            try:
                client.do_handshake()
                client_done = True
            except (ssl.SSLWantReadError, ssl.SSLWantWriteError):
                pass
        data = client_out.read()
        transferred += len(data)
        if transferred > 1048576:
            raise ValueError('TLS handshake exceeded budget')
        if data:
            server_in.write(data)
        if not server_done:
            try:
                server.do_handshake()
                server_done = True
            except (ssl.SSLWantReadError, ssl.SSLWantWriteError):
                pass
        data = server_out.read()
        transferred += len(data)
        if transferred > 1048576:
            raise ValueError('TLS handshake exceeded budget')
        if data:
            client_in.write(data)
        if client_done and server_done:
            if (client.version() not in ('TLSv1.2', 'TLSv1.3') or
                    client.selected_alpn_protocol() != 'http/1.1' or
                    not client.getpeercert(binary_form=True)):
                raise ValueError('TLS handshake rejected')
            return
    raise ValueError('TLS handshake incomplete')
