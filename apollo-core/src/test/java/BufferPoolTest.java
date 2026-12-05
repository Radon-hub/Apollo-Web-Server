
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;

import io.radon.core.BufferPool;
import org.junit.jupiter.api.Test;

class BufferPoolTest {

    @Test
    void acquireReturnsClearedDirectSlab() {
        BufferPool pool = new BufferPool(1024, 4);
        ByteBuffer slab = pool.acquire();
        assertTrue(slab.isDirect());
        assertEquals(0, slab.position());
        assertEquals(1024, slab.limit());
    }

    @Test
    void releasedSlabIsReusedWithoutNewAllocation() {
        BufferPool pool = new BufferPool(1024, 4);
        ByteBuffer first = pool.acquire();
        first.put((byte) 1).put((byte) 2);
        pool.release(first);

        ByteBuffer second = pool.acquire();

        assertSame(first, second);
        assertEquals(0, second.position()); // cleared on release
        assertEquals(1, pool.allocated());
    }

    @Test
    void outstandingTracksAcquireAndRelease() {
        BufferPool pool = new BufferPool(1024, 4);
        ByteBuffer a = pool.acquire();
        ByteBuffer b = pool.acquire();
        assertEquals(2, pool.outstanding());
        pool.release(a);
        pool.release(b);
        assertEquals(0, pool.outstanding());
    }

    @Test
    void slabsBeyondMaxPooledAreDropped() {
        BufferPool pool = new BufferPool(1024, 1);
        ByteBuffer a = pool.acquire();
        ByteBuffer b = pool.acquire();
        pool.release(a);
        pool.release(b);
        assertEquals(1, pool.pooled());
        assertEquals(2, pool.allocated());
    }

    @Test
    void releasingMoreThanAcquiredIsRejected() {
        BufferPool pool = new BufferPool(1024, 4);
        ByteBuffer slab = pool.acquire();
        pool.release(slab);
        assertThrows(IllegalStateException.class, () -> pool.release(slab));
    }

    @Test
    void foreignBuffersAreRejected() {
        BufferPool pool = new BufferPool(1024, 4);
        pool.acquire();
        assertThrows(IllegalArgumentException.class, () -> pool.release(ByteBuffer.allocate(1024)));
        assertThrows(IllegalArgumentException.class, () -> pool.release(ByteBuffer.allocateDirect(512)));
    }
}