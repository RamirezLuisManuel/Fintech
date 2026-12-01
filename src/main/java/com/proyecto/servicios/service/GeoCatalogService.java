package com.proyecto.servicios.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.text.Collator;
import java.text.Normalizer;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Servicio de catálogos geográficos 100% basado en APIs externas (sin tablas en BD):
 *  - Países, Estados y Municipios/Ciudades: CountriesNow API (HTTPS, gratuita, sin API key)
 *  - Colonias / Asentamientos por Código Postal: Zippopotam.us API (HTTPS, gratuita, sin API key)
 * Incluye caché en memoria con TTL de 12 horas para respuestas instantáneas.
 */
@Service
public class GeoCatalogService {

    private static final Logger log = LoggerFactory.getLogger(GeoCatalogService.class);
    private static final long CACHE_TTL_MS = Duration.ofHours(12).toMillis();
    private static final Locale ES_MX = Locale.forLanguageTag("es-MX");

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Value("${geo.countriesnow.url:https://countriesnow.space/api/v0.1}")
    private String countriesNowUrl;

    @Value("${geo.zippopotam.url:https://api.zippopotam.us}")
    private String zippopotamUrl;

    private volatile GeoSnapshot snapshot;
    private volatile long snapshotLoadedAt = 0L;

    private final Map<String, CachedList<String>> citiesCache = new ConcurrentHashMap<>();
    private final Map<String, CachedList<ColoniaEntry>> postalCache = new ConcurrentHashMap<>();

    public record StateEntry(int id, int countryId, String countryApiName, String nombre, String code) {}

    public record CountryEntry(int id, String nombreEs, String apiName, String iso2, List<StateEntry> states) {}

    public record ColoniaEntry(String nombre, String codigoPostal, String estado) {}

    private record CachedList<T>(List<T> items, long loadedAt) {
        boolean isExpired() {
            return System.currentTimeMillis() - loadedAt > CACHE_TTL_MS;
        }
    }

    private static class GeoSnapshot {
        final List<CountryEntry> countries;
        final Map<Integer, CountryEntry> countryById;
        final Map<String, CountryEntry> countryByKey;
        final Map<Integer, StateEntry> stateById;

        GeoSnapshot(List<CountryEntry> countries,
                    Map<Integer, CountryEntry> countryById,
                    Map<String, CountryEntry> countryByKey,
                    Map<Integer, StateEntry> stateById) {
            this.countries = countries;
            this.countryById = countryById;
            this.countryByKey = countryByKey;
            this.stateById = stateById;
        }
    }

    public List<Map<String, Object>> obtenerPaises(String query) {
        GeoSnapshot snap = getOrLoadSnapshot();
        List<Map<String, Object>> result = new ArrayList<>();
        for (CountryEntry c : snap.countries) {
            if (matchesQuery(c.nombreEs(), query) || matchesQuery(c.apiName(), query)) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", c.id());
                item.put("nombre", c.nombreEs());
                item.put("iso2", c.iso2());
                item.put("apiName", c.apiName());
                result.add(item);
            }
        }
        Map<String, Object> otro = new LinkedHashMap<>();
        otro.put("id", -1);
        otro.put("nombre", "Otro");
        otro.put("iso2", "");
        otro.put("apiName", "");
        result.add(otro);
        return result;
    }

    public List<Map<String, Object>> obtenerEstados(Integer paisId, String paisNombre, String query) {
        GeoSnapshot snap = getOrLoadSnapshot();
        CountryEntry country = resolveCountry(snap, paisId, paisNombre);
        List<Map<String, Object>> result = new ArrayList<>();
        if (country != null) {
            for (StateEntry s : country.states()) {
                if (matchesQuery(s.nombre(), query)) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("id", s.id());
                    item.put("nombre", s.nombre());
                    item.put("code", s.code());
                    result.add(item);
                }
            }
        }
        Map<String, Object> otro = new LinkedHashMap<>();
        otro.put("id", -1);
        otro.put("nombre", "Otro");
        result.add(otro);
        return result;
    }

    public List<Map<String, Object>> obtenerMunicipios(Integer estadoId, String paisNombre, String estadoNombre, String query) {
        GeoSnapshot snap = getOrLoadSnapshot();
        String apiCountry = null;
        String apiState = null;

        if (estadoId != null && estadoId > 0) {
            StateEntry stateEntry = snap.stateById.get(estadoId);
            if (stateEntry != null) {
                apiCountry = stateEntry.countryApiName();
                apiState = stateEntry.nombre();
            }
        }
        if ((apiCountry == null || apiState == null) && paisNombre != null && !paisNombre.isBlank()
                && estadoNombre != null && !estadoNombre.isBlank()) {
            CountryEntry country = resolveCountry(snap, null, paisNombre);
            apiCountry = country != null ? country.apiName() : paisNombre.trim();
            apiState = estadoNombre.trim();
        }

        List<Map<String, Object>> result = new ArrayList<>();
        if (apiCountry != null && apiState != null) {
            List<String> cities = fetchCitiesForState(apiCountry, apiState);
            int idx = 1;
            for (String city : cities) {
                if (matchesQuery(city, query)) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("id", idx);
                    item.put("nombre", city);
                    result.add(item);
                }
                idx++;
            }
        }

        Map<String, Object> otro = new LinkedHashMap<>();
        otro.put("id", -1);
        otro.put("nombre", "Otro");
        result.add(otro);
        return result;
    }

    public List<Map<String, Object>> obtenerColoniasPorCodigoPostal(String codigoPostal, String paisIso2, String query) {
        List<Map<String, Object>> result = new ArrayList<>();
        if (codigoPostal != null && !codigoPostal.isBlank()) {
            String cleanCp = codigoPostal.trim();
            String cleanIso = (paisIso2 == null || paisIso2.isBlank()) ? "mx" : paisIso2.trim().toLowerCase(Locale.ROOT);
            List<ColoniaEntry> colonias = fetchColoniasByPostalCode(cleanIso, cleanCp);
            int idx = 1;
            for (ColoniaEntry col : colonias) {
                if (matchesQuery(col.nombre(), query)) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("id", idx);
                    item.put("nombre", col.nombre());
                    item.put("codigoPostal", col.codigoPostal());
                    item.put("estado", col.estado());
                    result.add(item);
                }
                idx++;
            }
        }

        Map<String, Object> otra = new LinkedHashMap<>();
        otra.put("id", -1);
        otra.put("nombre", "Otra");
        otra.put("codigoPostal", null);
        result.add(otra);
        return result;
    }

    private CountryEntry resolveCountry(GeoSnapshot snap, Integer paisId, String paisNombre) {
        if (paisId != null && paisId > 0) {
            CountryEntry byId = snap.countryById.get(paisId);
            if (byId != null) return byId;
        }
        if (paisNombre != null && !paisNombre.isBlank()) {
            return snap.countryByKey.get(normalize(paisNombre));
        }
        return null;
    }

    private GeoSnapshot getOrLoadSnapshot() {
        GeoSnapshot current = snapshot;
        if (current != null && (System.currentTimeMillis() - snapshotLoadedAt) < CACHE_TTL_MS) {
            return current;
        }
        synchronized (this) {
            if (snapshot != null && (System.currentTimeMillis() - snapshotLoadedAt) < CACHE_TTL_MS) {
                return snapshot;
            }
            GeoSnapshot loaded = loadSnapshotFromApi();
            if (!loaded.countries.isEmpty()) {
                snapshot = loaded;
                snapshotLoadedAt = System.currentTimeMillis();
            } else if (snapshot != null) {
                return snapshot;
            } else {
                snapshot = loaded;
            }
            return snapshot;
        }
    }

    private GeoSnapshot loadSnapshotFromApi() {
        List<CountryEntry> rawCountries = new ArrayList<>();
        try {
            String url = countriesNowUrl.replaceAll("/+$", "") + "/countries/states";
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                JsonNode root = objectMapper.readTree(response.body());
                JsonNode data = root.path("data");
                if (data.isArray()) {
                    for (JsonNode cNode : data) {
                        String apiName = cNode.path("name").asText("").trim();
                        String iso2 = cNode.path("iso2").asText("").trim().toUpperCase(Locale.ROOT);
                        if (apiName.isEmpty()) continue;

                        String nombreEs = resolveSpanishCountryName(iso2, apiName);
                        List<StateEntry> tempStates = new ArrayList<>();
                        JsonNode statesNode = cNode.path("states");
                        if (statesNode.isArray()) {
                            for (JsonNode sNode : statesNode) {
                                String sName = sNode.path("name").asText("").trim();
                                String sCode = sNode.path("state_code").asText("").trim();
                                if (!sName.isEmpty()) {
                                    tempStates.add(new StateEntry(0, 0, apiName, sName, sCode));
                                }
                            }
                        }
                        rawCountries.add(new CountryEntry(0, nombreEs, apiName, iso2, tempStates));
                    }
                }
            } else {
                log.warn("CountriesNow /countries/states respondió HTTP {}", response.statusCode());
            }
        } catch (Exception e) {
            log.warn("Error consultando CountriesNow /countries/states: {}", e.getMessage());
        }

        Collator collator = Collator.getInstance(ES_MX);
        collator.setStrength(Collator.PRIMARY);
        rawCountries.sort((a, b) -> {
            boolean aMx = "MX".equalsIgnoreCase(a.iso2());
            boolean bMx = "MX".equalsIgnoreCase(b.iso2());
            if (aMx && !bMx) return -1;
            if (!aMx && bMx) return 1;
            return collator.compare(a.nombreEs(), b.nombreEs());
        });

        List<CountryEntry> finalCountries = new ArrayList<>(rawCountries.size());
        Map<Integer, CountryEntry> countryById = new HashMap<>();
        Map<String, CountryEntry> countryByKey = new HashMap<>();
        Map<Integer, StateEntry> stateById = new HashMap<>();
        AtomicInteger countrySeq = new AtomicInteger(1);
        AtomicInteger stateSeq = new AtomicInteger(1);

        for (CountryEntry raw : rawCountries) {
            int cId = countrySeq.getAndIncrement();
            List<StateEntry> sortedStates = new ArrayList<>(raw.states());
            sortedStates.sort((a, b) -> collator.compare(a.nombre(), b.nombre()));

            List<StateEntry> numberedStates = new ArrayList<>(sortedStates.size());
            Set<String> seenStates = new HashSet<>();
            for (StateEntry st : sortedStates) {
                if (seenStates.add(normalize(st.nombre()))) {
                    int sId = stateSeq.getAndIncrement();
                    StateEntry numbered = new StateEntry(sId, cId, raw.apiName(), st.nombre(), st.code());
                    numberedStates.add(numbered);
                    stateById.put(sId, numbered);
                }
            }

            CountryEntry finalCountry = new CountryEntry(
                    cId, raw.nombreEs(), raw.apiName(), raw.iso2(), Collections.unmodifiableList(numberedStates));
            finalCountries.add(finalCountry);
            countryById.put(cId, finalCountry);
            countryByKey.put(normalize(finalCountry.nombreEs()), finalCountry);
            countryByKey.put(normalize(finalCountry.apiName()), finalCountry);
            if (!finalCountry.iso2().isEmpty()) {
                countryByKey.put(normalize(finalCountry.iso2()), finalCountry);
            }
        }

        log.info("Catálogo geográfico cargado desde CountriesNow: {} países, {} estados",
                finalCountries.size(), stateById.size());
        return new GeoSnapshot(
                Collections.unmodifiableList(finalCountries),
                Collections.unmodifiableMap(countryById),
                Collections.unmodifiableMap(countryByKey),
                Collections.unmodifiableMap(stateById));
    }

    private List<String> fetchCitiesForState(String apiCountry, String apiState) {
        String cacheKey = normalize(apiCountry) + "|" + normalize(apiState);
        CachedList<String> cached = citiesCache.get(cacheKey);
        if (cached != null && !cached.isExpired()) {
            return cached.items();
        }

        List<String> cities = new ArrayList<>();
        try {
            String url = countriesNowUrl.replaceAll("/+$", "") + "/countries/state/cities";
            Map<String, String> payload = new LinkedHashMap<>();
            payload.put("country", apiCountry);
            payload.put("state", apiState);
            String jsonBody = objectMapper.writeValueAsString(payload);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(12))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                JsonNode root = objectMapper.readTree(response.body());
                JsonNode data = root.path("data");
                if (data.isArray()) {
                    Set<String> seen = new HashSet<>();
                    for (JsonNode item : data) {
                        String name = item.asText("").trim();
                        if (!name.isEmpty() && seen.add(normalize(name))) {
                            cities.add(name);
                        }
                    }
                    Collator collator = Collator.getInstance(ES_MX);
                    collator.setStrength(Collator.PRIMARY);
                    cities.sort(collator::compare);
                    citiesCache.put(cacheKey, new CachedList<>(Collections.unmodifiableList(cities), System.currentTimeMillis()));
                }
            } else {
                log.warn("CountriesNow /countries/state/cities ({}, {}) respondió HTTP {}", apiCountry, apiState, response.statusCode());
            }
        } catch (Exception e) {
            log.warn("Error consultando ciudades de {}, {}: {}", apiCountry, apiState, e.getMessage());
        }
        return cities;
    }

    private List<ColoniaEntry> fetchColoniasByPostalCode(String iso2Lower, String codigoPostal) {
        String cacheKey = iso2Lower + "|" + codigoPostal;
        CachedList<ColoniaEntry> cached = postalCache.get(cacheKey);
        if (cached != null && !cached.isExpired()) {
            return cached.items();
        }

        List<ColoniaEntry> colonias = new ArrayList<>();
        try {
            String encodedIso = URLEncoder.encode(iso2Lower, StandardCharsets.UTF_8);
            String encodedCp = URLEncoder.encode(codigoPostal, StandardCharsets.UTF_8);
            String url = zippopotamUrl.replaceAll("/+$", "") + "/" + encodedIso + "/" + encodedCp;

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(8))
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() == 200) {
                JsonNode root = objectMapper.readTree(response.body());
                JsonNode places = root.path("places");
                if (places.isArray()) {
                    Set<String> seen = new HashSet<>();
                    for (JsonNode p : places) {
                        String placeName = p.path("place name").asText("").trim();
                        String state = p.path("state").asText("").trim();
                        if (!placeName.isEmpty() && seen.add(normalize(placeName))) {
                            colonias.add(new ColoniaEntry(placeName, codigoPostal, state));
                        }
                    }
                    Collator collator = Collator.getInstance(ES_MX);
                    collator.setStrength(Collator.PRIMARY);
                    colonias.sort((a, b) -> collator.compare(a.nombre(), b.nombre()));
                    postalCache.put(cacheKey, new CachedList<>(Collections.unmodifiableList(colonias), System.currentTimeMillis()));
                }
            }
        } catch (Exception e) {
            log.warn("Error consultando Zippopotam ({}/{}): {}", iso2Lower, codigoPostal, e.getMessage());
        }
        return colonias;
    }

    private String resolveSpanishCountryName(String iso2, String fallbackEnglish) {
        if (iso2 != null && iso2.length() == 2) {
            String localized = new Locale("", iso2).getDisplayCountry(ES_MX);
            if (localized != null && !localized.isBlank() && !localized.equalsIgnoreCase(iso2)) {
                return localized;
            }
        }
        return fallbackEnglish;
    }

    private String normalize(String text) {
        if (text == null) return "";
        String decomposed = Normalizer.normalize(text, Normalizer.Form.NFD);
        return decomposed.replaceAll("\\p{InCombiningDiacriticalMarks}+", "").toLowerCase(Locale.ROOT).trim();
    }

    private boolean matchesQuery(String nombre, String q) {
        if (q == null || q.isBlank()) return true;
        String normNombre = normalize(nombre);
        String[] tokens = normalize(q).split("\\s+");
        for (String token : tokens) {
            if (!token.isEmpty() && !normNombre.contains(token)) {
                return false;
            }
        }
        return true;
    }
}
