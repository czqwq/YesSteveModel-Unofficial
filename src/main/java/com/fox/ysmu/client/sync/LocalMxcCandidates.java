package com.fox.ysmu.client.sync;

import java.io.IOException;
import java.nio.file.FileSystemException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;

import javax.annotation.Nullable;

import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.format.MxcCatalogSource;
import com.fox.ysmu.model.resource.mxc.MxcContainer;
import com.fox.ysmu.model.resource.mxc.MxcModelReader;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.network.message.MxcAssetPacket.Identity;

/**
 * CatalogIndexSnapshot.java:21-34,44-63 and RemoteCatalogActivation.java:195-247. Borrow one
 * published local catalog per activation. The 1.7 cache, settings and roaming all use the advertised
 * revision, so a different container cannot stand in for it, even for a hash-based model id.
 */
final class LocalMxcCandidates {

    record Match(MxcCatalogSource source, MxcContainer metadata, RawYsmModel manifest) {}

    private Map<Identity, Candidates> index;

    @Nullable
    Match open(Identity identity) throws IOException {
        var matches = candidates(identity);
        return matches == null ? null : matches.open();
    }

    // Called only on cache workers. Iteration of the catalog view pins one complete publication.
    // ServerModelManager has already selected the winning source for each stable model id.
    private synchronized Candidates candidates(Identity identity) {
        if (index == null) {
            var snapshot = new HashMap<Identity, Candidates>();
            for (var entry : ServerModelManager.CACHE_NAME_INFO.entrySet()) {
                var source = entry.getValue()
                    .getMxcSource();
                if (source == null || !source.allowedForTransfer()) continue;
                var id = new Identity(source.modelId(), source.containerId(), source.metadataPrefixLength());
                snapshot.computeIfAbsent(id, ignored -> new Candidates()).sources.add(source);
            }
            index = snapshot;
        }
        return index.get(identity);
    }

    private static final class Candidates {

        final List<MxcCatalogSource> sources = new ArrayList<>();
        private Match selected;

        // Aliases can hit different legacy cache files on different workers. Verify the shared
        // candidate once without serializing unrelated files or holding the catalog monitor.
        @Nullable
        synchronized Match open() throws IOException {
            if (selected != null) return selected;
            for (var candidate : sources) {
                if (!candidate.allowedForTransfer()) continue;
                try {
                    var metadata = candidate.metadata();
                    selected = new Match(candidate, metadata, MxcModelReader.readCatalog(metadata));
                    return selected;
                } catch (FileSystemException | SecurityException | CancellationException unavailable) {
                    throw unavailable;
                } catch (IOException | RuntimeException invalidContent) {
                    // A replaced file is no longer this candidate. Keep probing the remaining sources.
                }
            }
            return null;
        }
    }
}
