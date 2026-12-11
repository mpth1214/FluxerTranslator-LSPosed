#pragma once

#include <cstddef>
#include <string>

namespace fluxer {

bool is_gateway_handshake(const void* buf, int len);
bool strip_gateway_compression(const void* buf, int len, std::string& out);

void mark_gateway(const std::string& conn_key);
bool is_gateway(const std::string& conn_key);

// Feed a chunk returned by SSL_read. Complete WS frames are translated in
// place in `buf`. Returns the byte count to hand back to the caller.
int process_read_chunk(const std::string& conn_key, void* buf, int len, int capacity);

// Content-based gateway detection for the address-hooked (stripped) build:
// returns true if `buf` looks like gateway plaintext (WS frame carrying a
// gateway JSON dispatch, or raw gateway JSON). Used to auto-register a
// connection when the SSL_write handshake hook is unavailable.
bool looks_like_gateway(const void* buf, int len);

void drop_connection(const std::string& conn_key);
std::string status_string();

// Translate a decompressed gateway JSON buffer in place. Returns the new
// used length, or the original length when nothing changed / no room.
size_t translate_decompressed(void* dst, size_t capacity, size_t used);

// Translate REST history messages in one complete HTTP response held in buf.
// Handles chunked + gzip JSON arrays of message objects. Returns the new
// byte count, or the original when nothing changed / no room / not applicable.
int process_rest_response(void* buf, int len, int capacity);

}  // namespace fluxer
