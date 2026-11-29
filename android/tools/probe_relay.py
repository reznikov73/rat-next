import socket, sys
def probe(rid):
    try:
        s = socket.create_connection(("193.7.203.222", 8889), timeout=8)
        s.sendall(("CONNECT %s\n" % rid).encode())
        s.settimeout(6)
        data = b""
        try:
            data = s.recv(200)
        except Exception as e:
            data = b"<no answer: %s>" % str(e).encode()
        print(rid, "->", data[:120])
        s.close()
    except Exception as e:
        print(rid, "-> dial error", e)
for rid in sys.argv[1:]:
    probe(rid)
