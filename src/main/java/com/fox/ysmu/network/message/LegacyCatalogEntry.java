package com.fox.ysmu.network.message;

import javax.annotation.Nullable;

import com.fox.ysmu.model.catalog.CatalogLocation;

/** Snapshot the public address with the cache file before leaving the owning thread. */
record LegacyCatalogEntry(String fileName, @Nullable CatalogLocation location) {}
