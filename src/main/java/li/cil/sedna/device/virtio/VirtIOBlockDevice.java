package li.cil.sedna.device.virtio;

import li.cil.ceres.api.Serialized;
import li.cil.sedna.api.Sizes;
import li.cil.sedna.api.device.BlockDevice;
import li.cil.sedna.api.device.Steppable;
import li.cil.sedna.api.memory.MemoryAccessException;
import li.cil.sedna.api.memory.MemoryMap;
import li.cil.sedna.device.block.NullBlockDevice;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ReadOnlyBufferException;

public final class VirtIOBlockDevice extends AbstractVirtIODevice implements Steppable, Closeable {
    private static final int VIRTIO_BLK_SECTOR_SIZE = 512;

    /**
     * Maximum size of any single segment is in {@code size_max}.
     */
    private static final int VIRTIO_BLK_F_SIZE_MAX = 1 << 1;
    /**
     * Maximum number of segments in a request is in {@code seg_max}.
     */
    private static final int VIRTIO_BLK_F_SEG_MAX = 1 << 2;
    /**
     * Disk-style geometry specified in {@code geometry}.
     */
    private static final int VIRTIO_BLK_F_GEOMETRY = 1 << 4;
    /**
     * Device is read-only.
     */
    private static final int VIRTIO_BLK_F_RO = 1 << 5;
    /**
     * Block size of disk is in {@code blk_size}.
     */
    private static final int VIRTIO_BLK_F_BLK_SIZE = 1 << 6;
    /**
     * Cache flush command support.
     */
    private static final int VIRTIO_BLK_F_FLUSH = 1 << 9;
    /**
     * Device exports information on optimal I/O alignment.
     */
    private static final int VIRTIO_BLK_F_TOPOLOGY = 1 << 10;
    /**
     * Device can toggle its cache between writeback and writethrough modes.
     */
    private static final int VIRTIO_BLK_F_CONFIG_WCE = 1 << 11;
    /**
     * Device can support discard command, maximum discard sectors size in {@code max_discard_sectors} and
     * maximum discard segment number in {@code max_discard_seg}.
     */
    private static final int VIRTIO_BLK_F_DISCARD = 1 << 13;
    /**
     * Device can support write zeroes command, maximum write zeroes sectors size in {@code max_write_zeroes_sectors}
     * and maximum write zeroes segment number in {@code max_write_zeroes_seg}.
     */
    private static final int VIRTIO_BLK_F_WRITE_ZEROES = 1 << 14;

    private static final int VIRTIO_BLK_CFG_CAPACITY_OFFSET = 0;
    private static final int VIRTIO_BLK_CFG_CAPACITYH_OFFSET = 4;
    private static final int VIRTIO_BLK_CFG_SIZE_MAX_OFFSET = 8;
    private static final int VIRTIO_BLK_CFG_SEG_MAX_OFFSET = 12;
    private static final int VIRTIO_BLK_CFG_GEOMETRY_CYLINDERS_OFFSET = 16;
    private static final int VIRTIO_BLK_CFG_GEOMETRY_HEADS_OFFSET = 18;
    private static final int VIRTIO_BLK_CFG_GEOMETRY_SECTORS_OFFSET = 19;
    private static final int VIRTIO_BLK_CFG_BLK_SIZE_OFFSET = 20;
    private static final int VIRTIO_BLK_CFG_TOPOLOGY_PHYSICAL_BLOCK_EXP_OFFSET = 24;
    private static final int VIRTIO_BLK_CFG_TOPOLOGY_ALIGNMENT_OFFSET_OFFSET = 25;
    private static final int VIRTIO_BLK_CFG_TOPOLOGY_MIN_IO_SIZE_OFFSET = 26;
    private static final int VIRTIO_BLK_CFG_TOPOLOGY_OPT_IO_SIZE_OFFSET = 28;
    private static final int VIRTIO_BLK_CFG_WRITEBACK_OFFSET = 32;
    private static final int VIRTIO_BLK_CFG_MAX_DISCARD_SECTORS_OFFSET = 36;
    private static final int VIRTIO_BLK_CFG_MAX_DISCARD_SEG_OFFSET = 40;
    private static final int VIRTIO_BLK_CFG_DISCARD_SECTOR_ALIGNMENT_OFFSET = 44;
    private static final int VIRTIO_BLK_CFG_MAX_WRITE_ZEROES_SECTORS_OFFSET = 48;
    private static final int VIRTIO_BLK_CFG_MAX_WRITE_ZEROES_SEG_OFFSET = 52;
    private static final int VIRTIO_BLK_CFG_WRITE_ZEROES_MAY_UNMAP_OFFSET = 56;

    private static final int VIRTIO_BLK_T_IN = 0;
    private static final int VIRTIO_BLK_T_OUT = 1;
    private static final int VIRTIO_BLK_T_FLUSH = 4;
    private static final int VIRTIO_BLK_T_DISCARD = 11;
    private static final int VIRTIO_BLK_T_WRITE_ZEROES = 13;

    private static final int VIRTIO_BLK_S_OK = 0;
    private static final int VIRTIO_BLK_S_IOERR = 1;
    private static final int VIRTIO_BLK_S_UNSUPP = 2;

    private static final int VIRTQ_REQUEST = 0;

    private static final int MAX_SEGMENT_SIZE = 32 * VIRTIO_BLK_SECTOR_SIZE;

    // Reported as seg_max. A request chain is a header, the data segments and a status byte, so this is
    // the longest chain the queue accepts less those two, as qemu reports. Some drivers (NetBSD's ld(4))
    // treat it as a hard limit, and fail transfers needing more segments.
    private static final int MAX_SEGMENT_COUNT = AbstractVirtqueue.VIRTQ_MAX_CHAIN_LENGTH - 2;

    // Both copy loops iterate, so this needs no relation to the request size.
    private static final int COPY_BUFFER_SIZE = 64 * 1024;

    // Linux auto-compute needs a decent minimum size or its int division goes zero.
    // At 16 * 63 = 1008 bytes we make sure small devices still show up with at least one cylinder.
    private static final int GEOMETRY_HEADS = 16;
    private static final int GEOMETRY_SECTORS = 63;
    private static final int GEOMETRY_MAX_CYLINDERS = 16383;

    private static final ThreadLocal<ByteBuffer> REQUEST_HEADER_BUFFER = ThreadLocal.withInitial(() ->
        ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN));
    private static final ThreadLocal<byte[]> COPY_BUFFER = ThreadLocal.withInitial(() -> new byte[COPY_BUFFER_SIZE]);

    private BlockDevice block;
    private int remainingByteProcessingQuota;
    @Serialized
    private boolean hasPendingRequest;

    private int maxBytesPerThousandCycles = 32;

    public VirtIOBlockDevice(final MemoryMap memoryMap, final boolean readonly) {
        this(memoryMap, NullBlockDevice.get(readonly));
    }

    public VirtIOBlockDevice(final MemoryMap memoryMap, final BlockDevice block) {
        this(memoryMap, block, VirtIODeviceSpec.DEFAULT_QUEUE_SIZE_MAX);
    }

    public VirtIOBlockDevice(final MemoryMap memoryMap, final boolean readonly, final int queueSizeMax) {
        this(memoryMap, NullBlockDevice.get(readonly), queueSizeMax);
    }

    public VirtIOBlockDevice(final MemoryMap memoryMap, final BlockDevice block, final int queueSizeMax) {
        super(memoryMap, VirtIODeviceSpec.builder(VirtIODeviceType.VIRTIO_DEVICE_ID_BLOCK_DEVICE)
            .configSpaceSize(56)
            .queueCount(1)
            .queueSizeMax(queueSizeMax)
            .features((block.isReadonly() ? VIRTIO_BLK_F_RO : 0) |
                VIRTIO_BLK_F_SIZE_MAX |
                VIRTIO_BLK_F_SEG_MAX |
                VIRTIO_BLK_F_GEOMETRY |
                VIRTIO_BLK_F_FLUSH)
            .build());
        this.block = block;
    }

    public void setMaxBytesPerThousandCycles(final int value) {
        if (value < 1) {
            throw new IllegalArgumentException("value must be larger than zero");
        }
        maxBytesPerThousandCycles = value;
    }

    /**
     * Replaces the backing block device and closes the previous one.
     * <p>
     * <em>Important:</em> a machine this is attached to must not be running when this is being
     * called, e.g. if the CPU is being run on a worker thread. Calling this will close the
     * previously assigned block device, which might otherwise be read from the worker, which
     * could cause out of bounds reads. In the worst case a JVM crash.
     */
    public void setBlock(final BlockDevice block) throws IOException {
        setBlock(block, true);
    }

    /**
     * Replaces the backing block device and closes the previous one.
     * <p>
     * Pass {@code notify = false} when calling this after a load, i.e. when the guest is expected
     * to already track the block device being attached. This ensures guest state and restored
     * device state stay in sync and we don't generate what would look like spurious resets.
     * <p>
     * <em>Important:</em> a machine this is attached to must not be running when this is being
     * called, e.g. if the CPU is being run on a worker thread. Calling this will close the
     * previously assigned block device, which might otherwise be read from the worker, which
     * could cause out of bounds reads. In the worst case a JVM crash.
     */
    public void setBlock(final BlockDevice block, final boolean notify) throws IOException {
        final BlockDevice oldBlock = this.block;
        this.block = block;
        if (notify) {
            notifyConfigChanged();
        }

        if (oldBlock != null) {
            oldBlock.close();
        }
    }

    @Override
    public void close() throws IOException {
        block.close();
    }

    @Override
    public void reset() {
        super.reset();
        hasPendingRequest = false;
    }

    @Override
    public void step(final int cycles) {
        final int byteQuota = Math.max(1, cycles * maxBytesPerThousandCycles / 1000);
        if (remainingByteProcessingQuota <= 0) {
            remainingByteProcessingQuota += byteQuota;
        } else {
            remainingByteProcessingQuota = byteQuota;
        }

        if (!hasPendingRequest) {
            return;
        }

        if ((getStatus() & VIRTIO_STATUS_FAILED) != 0) {
            return;
        }

        try {
            while (remainingByteProcessingQuota > 0) {
                final int processedBytes = processRequest();
                if (processedBytes < 0) {
                    break;
                }
                remainingByteProcessingQuota -= processedBytes;
            }
        } catch (final Throwable e) {
            error();
        }
    }

    @Override
    protected int loadConfig(final int offset, final int sizeLog2) {
        // struct virtio_blk_config {
        //     le64 capacity;
        //     le32 size_max;
        //     le32 seg_max;
        //     struct virtio_blk_geometry {
        //         le16 cylinders;
        //         u8 heads;
        //         u8 sectors;
        //     } geometry;
        //     le32 blk_size;
        //     struct virtio_blk_topology {
        //         // # of logical blocks per physical block (log2)
        //         u8 physical_block_exp;
        //         // offset of first aligned logical block
        //         u8 alignment_offset;
        //         // suggested minimum I/O size in blocks
        //         le16 min_io_size;
        //         // optimal (suggested maximum) I/O size in blocks
        //         le32 opt_io_size;
        //     } topology;
        //     u8 writeback;
        //     u8 unused0[3];
        //     le32 max_discard_sectors;
        //     le32 max_discard_seg;
        //     le32 discard_sector_alignment;
        //     le32 max_write_zeroes_sectors;
        //     le32 max_write_zeroes_seg;
        //     u8 write_zeroes_may_unmap;
        //     u8 unused1[3];
        // };
        switch (offset) {
            case VIRTIO_BLK_CFG_CAPACITY_OFFSET -> {
                return (int) (capacityToTotalSectorCount(block.getCapacity()) & 0xFFFFFFFFL);
            }
            case VIRTIO_BLK_CFG_CAPACITYH_OFFSET -> {
                return (int) (capacityToTotalSectorCount(block.getCapacity()) >>> 32);
            }
            case VIRTIO_BLK_CFG_SIZE_MAX_OFFSET -> {
                return MAX_SEGMENT_SIZE;
            }
            case VIRTIO_BLK_CFG_SEG_MAX_OFFSET -> {
                return MAX_SEGMENT_COUNT;
            }
            // Drivers *may* read this one as separate fields.
            case VIRTIO_BLK_CFG_GEOMETRY_CYLINDERS_OFFSET,
                 VIRTIO_BLK_CFG_GEOMETRY_CYLINDERS_OFFSET + 1,
                 VIRTIO_BLK_CFG_GEOMETRY_HEADS_OFFSET,
                 VIRTIO_BLK_CFG_GEOMETRY_SECTORS_OFFSET -> {
                final int geometry = getGeometryCylinders()
                    | (GEOMETRY_HEADS << 16)
                    | (GEOMETRY_SECTORS << 24);
                final int shift = (offset - VIRTIO_BLK_CFG_GEOMETRY_CYLINDERS_OFFSET) * Byte.SIZE;
                return (int) ((geometry >>> shift) & maskForSize(sizeLog2));
            }
        }
        return super.loadConfig(offset, sizeLog2);
    }

    @Override
    protected void storeConfig(final int offset, final long value, final int sizeLog2) {
        // No config fields that can be changed by driver.
    }

    @Override
    protected void handleQueueNotification(final int queueIndex) {
        hasPendingRequest = true;
    }

    private int processRequest() throws VirtIODeviceException, MemoryAccessException {
        final VirtqueueIterator queue = getQueueIterator(VIRTQ_REQUEST);
        if (queue == null) {
            hasPendingRequest = false;
            return -1;
        }

        if (!queue.hasNext()) {
            hasPendingRequest = false;
            return -1;
        }
        final DescriptorChain chain = queue.next();

        final int processedBytes = chain.readableBytes() + chain.writableBytes();

        // struct virtio_blk_req {
        //     le32 type;
        //     le32 reserved;
        //     le64 sector;
        //     u8 data[][512];
        //     u8 status;
        // };
        //
        // struct virtio_blk_discard_write_zeroes {
        //     le64 sector;
        //     le32 num_sectors;
        //     struct {
        //         le32 unmap:1;
        //         le32 reserved:31;
        //     } flags;
        // };

        final ByteBuffer header = getRequestHeaderBuffer();
        if (chain.readableBytes() < header.limit()) {
            throw new VirtIODeviceException();
        }

        chain.get(header);
        header.flip();

        final int type = header.getInt();
        header.getInt(); // reserved
        final long sector = header.getLong();

        // Fail requests while media change was not acknowledged. Avoids applying changes meant
        // for the old one to the new one.
        if (isConfigChangePending()) {
            chain.skip(chain.readableBytes());
            if (chain.writableBytes() > 0) {
                chain.skip(chain.writableBytes() - 1);
                chain.put((byte) VIRTIO_BLK_S_IOERR);
            }
            chain.use();
            return processedBytes;
        }

        switch (type) {
            case VIRTIO_BLK_T_IN: {
                // Expect to have completely read the header.
                if (chain.readableBytes() > 0) {
                    throw new VirtIODeviceException();
                }

                // Size of virtio_blk_req.data must be a multiple of 512.
                if ((chain.writableBytes() - 1) % VIRTIO_BLK_SECTOR_SIZE != 0) {
                    throw new VirtIODeviceException();
                }

                // Ensure driver respects virtio_blk_config.size_max and virtio_blk_config.seg_max.
                if (chain.writableBytes() > MAX_SEGMENT_COUNT * MAX_SEGMENT_SIZE + 1) {
                    chain.skip(chain.writableBytes() - 1);
                    chain.put((byte) VIRTIO_BLK_S_IOERR);
                    break;
                }

                final long offset = sector * VIRTIO_BLK_SECTOR_SIZE;
                int status = VIRTIO_BLK_S_OK;
                try {
                    final InputStream stream = block.getInputStream(offset);
                    final byte[] buffer = COPY_BUFFER.get();
                    final int requestedReadCount = chain.writableBytes() - 1;
                    int totalReadCount = 0;
                    while (totalReadCount < requestedReadCount) {
                        final int count = Math.min(buffer.length, requestedReadCount - totalReadCount);
                        final int readCount = stream.read(buffer, 0, count);
                        if (readCount < 0) {
                            break;
                        } else {
                            chain.put(buffer, 0, readCount);
                            totalReadCount += readCount;
                        }
                    }

                    chain.skip(chain.writableBytes() - 1);
                } catch (final IllegalArgumentException | IOException e) {
                    chain.skip(chain.writableBytes() - 1);
                    status = VIRTIO_BLK_S_IOERR;
                }

                chain.put((byte) status);
                break;
            }
            case VIRTIO_BLK_T_OUT: {
                // Only expect having to write status.
                if (chain.writableBytes() != 1) {
                    throw new VirtIODeviceException();
                }

                // Size of virtio_blk_req.data must be a multiple of 512.
                if (chain.readableBytes() % VIRTIO_BLK_SECTOR_SIZE != 0) {
                    throw new VirtIODeviceException();
                }

                // Ensure driver respects virtio_blk_config.size_max and virtio_blk_config.seg_max.
                if (chain.readableBytes() > MAX_SEGMENT_COUNT * MAX_SEGMENT_SIZE) {
                    chain.skip(chain.readableBytes());
                    chain.put((byte) VIRTIO_BLK_S_IOERR);
                    break;
                }

                final long offset = sector * VIRTIO_BLK_SECTOR_SIZE;
                int status = VIRTIO_BLK_S_OK;
                try {
                    final OutputStream stream = block.getOutputStream(offset);
                    final byte[] buffer = COPY_BUFFER.get();
                    final int requestedWriteCount = chain.readableBytes();
                    int totalWriteCount = 0;
                    while (totalWriteCount < requestedWriteCount) {
                        final int count = Math.min(buffer.length, requestedWriteCount - totalWriteCount);
                        chain.get(buffer, 0, count);
                        stream.write(buffer, 0, count);
                        totalWriteCount += count;
                    }
                } catch (final IllegalArgumentException | ReadOnlyBufferException | IOException e) {
                    status = VIRTIO_BLK_S_IOERR;
                }

                chain.skip(chain.readableBytes());
                chain.put((byte) status);
                break;
            }
            case VIRTIO_BLK_T_FLUSH: {
                // Expect to have completely read the header.
                if (chain.readableBytes() > 0) {
                    throw new VirtIODeviceException();
                }

                // Only expect having to write status.
                if (chain.writableBytes() != 1) {
                    throw new VirtIODeviceException();
                }

                block.flush();

                chain.put((byte) VIRTIO_BLK_S_OK);
                break;
            }
            case VIRTIO_BLK_T_DISCARD:
            case VIRTIO_BLK_T_WRITE_ZEROES:
            default: {
                chain.skip(chain.readableBytes());
                chain.skip(chain.writableBytes() - 1);
                chain.put((byte) VIRTIO_BLK_S_UNSUPP);
                break;
            }
        }

        chain.use();

        return processedBytes;
    }

    private int getGeometryCylinders() {
        final long totalSectors = capacityToTotalSectorCount(block.getCapacity());
        if (totalSectors <= 0) {
            return 0;
        }

        final long cylinders = totalSectors / (GEOMETRY_HEADS * GEOMETRY_SECTORS);
        return Math.clamp(cylinders, 1, GEOMETRY_MAX_CYLINDERS);
    }

    private static long maskForSize(final int sizeLog2) {
        return sizeLog2 >= Sizes.SIZE_64_LOG2 ? -1L : (1L << (Byte.SIZE << sizeLog2)) - 1;
    }

    private static long capacityToTotalSectorCount(final long capacity) {
        // We may lose some bytes here, but that's better than claiming there are
        // more bytes than there actually are.
        return capacity / VIRTIO_BLK_SECTOR_SIZE;
    }

    private static ByteBuffer getRequestHeaderBuffer() {
        return REQUEST_HEADER_BUFFER.get().clear();
    }
}
