package com.portfolio.deployops.domain;

/** Server-verified immutable data-only image; never carries registry credentials. */
public record SharedDependencyCacheDescriptor(int schemaVersion, String cacheKey, String scopeId,
    String contentHash, String builderReference, String platform, String repository, String manifestDigest,
    String configDigest, String layerDigest, String inventoryHash, String adapterVersion) {
    public String reference() { return repository + "@" + manifestDigest; }
}
