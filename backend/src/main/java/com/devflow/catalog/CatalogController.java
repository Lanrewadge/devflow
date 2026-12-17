package com.devflow.catalog;

import java.time.Duration;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class CatalogController {

    // Static per release, so clients can cache it and revalidate with If-None-Match
    private static final String ETAG = "\"catalog-v1\"";

    private final Catalog catalog;

    public CatalogController(Catalog catalog) {
        this.catalog = catalog;
    }

    @GetMapping("/api/v1/catalog")
    public ResponseEntity<Catalog.View> catalog(@RequestHeader(value = "If-None-Match", required = false) String ifNoneMatch) {
        CacheControl cache = CacheControl.maxAge(Duration.ofHours(1)).cachePrivate();
        if (ETAG.equals(ifNoneMatch)) {
            return ResponseEntity.status(304).eTag(ETAG).cacheControl(cache).build();
        }
        return ResponseEntity.ok().eTag(ETAG).cacheControl(cache).body(catalog.view());
    }
}
