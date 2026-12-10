# Offline Anvil layout inspection

FailGuard pins Paper 26.3 build 273 at source commit `f9a9898347343ac23a52f51fa1ac31180b560177`. The standalone `AnvilLayout` reader in `failguard-storage` examines structural metadata from one disposable offline region file. The same layout rules apply when the caller identifies a terrain, entity or POI directory. World identity, dimension identity and directory selection belong to the snapshot provider. [Compatibility](COMPATIBILITY.md)

The first two 4 KiB sectors contain 1,024 locations and 1,024 timestamps. For each slot, the reader derives the chunk coordinates from the region coordinates and the slot's column and row. It validates the sector span and its five-byte payload prefix and rejects overlaps, bad lengths and unsupported compression IDs. The pinned Paper patch derives an extended extent from the payload length when the encoded sector count is 255. The reader applies that rule with bounds and overlap checks before accepting entries. An external marker requires a matching coordinate-named `.mcc` regular file beside the region, within the configured size limit. [Region format](https://minecraft.wiki/w/Region_file_format) · [Pinned Paper RegionFile patch](https://github.com/PaperMC/Paper/blob/f9a9898347343ac23a52f51fa1ac31180b560177/paper-server/patches/sources/net/minecraft/world/level/chunk/storage/RegionFile.java.patch)

The parser accepts absent final-sector padding when the sector is allocated and every payload fits the physical file. The lead reported that all 12 offline regions from stock Paper 26.3 in the M6 review sample ended at the final payload after abrupt exit. [Native review evidence](https://github.com/Maticcm/FailGuard/pull/4#pullrequestreview-6286211743)

The parser reads headers and prefixes and obtains sidecar metadata. Memory use is bounded by the fixed 1,024 slots and two header buffers. It returns immutable metadata in slot order and requires the caller to control writers and directory entries. The timestamp is a stored observation. The source must be offline and independently acquired.

Future qualification requires pinned stock Paper-produced fixtures, bounded decompression and NBT traversal, and independent comparisons of dimensions, block states, block entities, entity relationships, POIs, scheduled ticks, generator settings, datapacks and player-state dependencies. Activation and pruning require the authoritative checkpoint and retention decisions.

## Verification

On Zorin OS 18.2 with JDK 25, `./gradlew --no-daemon :failguard-storage:test --warning-mode fail` passed eight synthetic layout tests. The controls cover terrain/entity/POI layout, negative coordinates, unsigned timestamps, limits, corrupt and truncated sectors, overlapping spans, unsupported compression, missing/empty/oversized/linked sidecars, a sparse 128 MiB input, the pinned Paper extended count with overlap and oversized-length rejection, and paired valid unpadded and one-byte-truncated final payloads. Native Paper and Windows qualification remain open.

Reviewer validation on Windows used 12 unpadded terrain files produced by stock Paper 26.3 build 273. An independent header walk agreed on all 1,610 occupied slots, chunk coordinates and start sectors. Native entity and POI data, payload integrity and activation still require qualification.
