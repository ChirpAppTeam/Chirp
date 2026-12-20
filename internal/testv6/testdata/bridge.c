/* Test-only stdio adapter for the public header. Frames contain big-endian
 * uint32 op/count and length-prefixed byte strings. No network or secret logs. */
#include "ChirpMLSNative.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#ifdef _WIN32
#include <fcntl.h>
#include <io.h>
#endif
#ifdef __APPLE__
#include "tone.h"
#endif

_Static_assert(CHIRP_VERIFY_STATUS == 27, "status ABI operation number");

_Static_assert(CHIRP_ACTIVATE == 53 && CHIRP_VERIFY_READY == 60 && CHIRP_ROUND_START == 63 &&
               CHIRP_PERMIT_BEGIN == 64 && CHIRP_PERMIT_FINISH == 65, "round ABI");
_Static_assert(CHIRP_TRUST_SET == 70 && CHIRP_TRUST_READY == 71 &&
               CHIRP_TRUST_CHECK == 72 && CHIRP_TRUST_VIEW == 73, "report ABI");
_Static_assert(CHIRP_SWITCH_BEGIN == 68 && CHIRP_SUSPEND == 69 &&
               CHIRP_ROTATE_CHALLENGE == 74 && CHIRP_ROTATE_REPORT == 75 &&
               CHIRP_ROTATE_ACTIVATE == 76 && CHIRP_FRAME_ABI == 2, "rotation ABI");

static uint32_t read32(void) {
    uint8_t b[4];
    if (fread(b,1,4,stdin)!=4) exit(2);
    return (uint32_t)b[0]<<24 | (uint32_t)b[1]<<16 | (uint32_t)b[2]<<8 | b[3];
}
static void write32(uint32_t x) {
    uint8_t b[4] = {x>>24,x>>16,x>>8,x};
    if (fwrite(b,1,4,stdout)!=4) exit(2);
}
static ChirpBytes read_bytes(void) {
    uint32_t n=read32();
    if(n>262144) exit(2);
    uint8_t *p=malloc(n+1);
    if(!p || fread(p,1,n,stdin)!=n) exit(2);
    return (ChirpBytes){p,n};
}
int main(void) {
#ifdef _WIN32
    if (_setmode(_fileno(stdin), _O_BINARY) == -1 ||
        _setmode(_fileno(stdout), _O_BINARY) == -1) return 2;
#endif
    ChirpBytes sid=read_bytes(),origin=read_bytes();
    ChirpMLSContext *ctx=chirp_mls_new(sid,origin);
    free((void*)sid.ptr); free((void*)origin.ptr);
    if(!ctx) return 2;
    uint8_t active_round[32] = {0};
    int active=0;
    for(;;) {
        uint32_t op=read32();
        if(!op) break;
        uint32_t n=read32();
        if(n>6) return 2;
        ChirpBytes args[6];
        for(uint32_t i=0;i<n;i++) args[i]=read_bytes();
        ChirpBuffer out={0};
        // Test only. Exercise real frame bindings, including reacquisition
        // on every packet. No test interface can read a key or supply an IV.
        uint8_t media[4126+40];
        int32_t status;
        if ((op==101 || op==102) && n==2 && args[0].len==32) {
            ChirpVoiceSession *s=chirp_voice_acquire(ctx);
            ChirpVoiceBinding *b=chirp_voice_bind(s,args[0].ptr,op==101);
            size_t used=0;
            ChirpFrameReceipt receipt={0};
            size_t prefix=op==102 ? 40 : 0;
            int32_t result=b && (op==102 || active) ? chirp_voice_intent(s,1,1) : CHIRP_FRAME_DENIED;
            if(result==CHIRP_FRAME_OK)
                result=chirp_voice_frame(b,op==101 ? active_round : NULL,args[1].ptr,args[1].len,
                                         media+prefix,4126,&used,&receipt);
            if(result==CHIRP_FRAME_OK && op==102) {
                uint64_t left=0;
                result=chirp_voice_valid_source(b,receipt,media,&left);
                if(result==CHIRP_FRAME_OK && !left) return 2;
                for(int i=0;i<8;i++) media[39-i]=(uint8_t)(left>>(8*i));
            }
            // An internal failure must never satisfy a negative packet test.
            status=result==CHIRP_FRAME_INTERNAL ? -2 : -1;
            if(result==CHIRP_FRAME_OK && chirp_voice_valid(b,receipt)){
                status=0;out.ptr=media;out.len=prefix+used;
            }
            chirp_voice_unbind(b);chirp_voice_binding_release(b);chirp_voice_release(s);
        }
#ifdef __APPLE__
        else if(op==103 && n==0) {
            out.ptr=media;
            out.len=tone_encode(media,sizeof media);
            status=out.len ? 0 : -1;
        } else if(op==104 && n==2 && args[0].len==1) {
            status=tone_decode(args[0].ptr[0],args[1]) ? 0 : -1;
        }
#endif
        else status=chirp_mls_call(ctx,op,args,n,&out);
        // Forward malformed calls too. A success with the wrong arity is
        // a broken ABI, not an ordinary negative test result.
        if(status==0 && ((op==CHIRP_ROTATE_CHALLENGE && (n!=1 || out.len!=32)) ||
                         (op==CHIRP_ROTATE_REPORT && n!=3) ||
                         (op==CHIRP_SWITCH_BEGIN && n!=1) ||
                         (op==CHIRP_SUSPEND && n!=2))) return 2;
        if(op==CHIRP_ACTIVATE || op==CHIRP_ROTATE_ACTIVATE) {
            active=0;
            memset(active_round,0,sizeof active_round);
            if(status==0) {
                if(n!=(op==CHIRP_ACTIVATE ? 4u : 5u) || args[0].len!=sizeof active_round) return 2;
                memcpy(active_round,args[0].ptr,sizeof active_round);
                active=1;
            }
        }
        if(status==-2 || (status==0 && (op==CHIRP_ROOM_LEAVE || op==CHIRP_RETIRE ||
                                        op==CHIRP_SUSPEND || op==CHIRP_ROOM_ENTER))) {
            active=0;
            memset(active_round,0,sizeof active_round);
        }
        for(uint32_t i=0;i<n;i++){
            volatile uint8_t *p=(volatile uint8_t*)args[i].ptr;
            for(size_t j=0;j<args[i].len;j++) p[j]=0;
            free((void*)args[i].ptr);
        }
        write32((uint32_t)status); write32((uint32_t)out.len);
        if(out.len && fwrite(out.ptr,1,out.len,stdout)!=out.len) return 2;
        if(out.ptr!=media) chirp_mls_buffer_free(out);
        if(fflush(stdout)) return 2;
    }
#ifdef __APPLE__
    tone_close();
#endif
    chirp_mls_free(ctx);
    return 0;
}
