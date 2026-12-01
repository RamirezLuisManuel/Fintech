package com.proyecto.servicios.controller;

import com.proyecto.servicios.entity.CatOcupacion;
import com.proyecto.servicios.model.GenericResponse;
import com.proyecto.servicios.repositorys.CatOcupacionRepository;
import com.proyecto.servicios.service.GeoCatalogService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/catalogos")
public class CatalogoController {

    @Autowired
    private GeoCatalogService geoCatalogService;

    @Autowired
    private CatOcupacionRepository catOcupacionRepository;

    private String normalize(String text) {
        if (text == null) return "";
        String decomposed = Normalizer.normalize(text, Normalizer.Form.NFD);
        return decomposed.replaceAll("\\p{InCombiningDiacriticalMarks}+", "").toLowerCase().trim();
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

    @GetMapping("/paises")
    public ResponseEntity<GenericResponse<List<Map<String, Object>>>> obtenerPaises(
            @RequestParam(required = false) String q) {
        List<Map<String, Object>> result = geoCatalogService.obtenerPaises(q);
        return ResponseEntity.ok(GenericResponse.exito("Catálogo de países obtenido exitosamente", result));
    }

    @GetMapping("/ocupaciones")
    public ResponseEntity<GenericResponse<List<Map<String, Object>>>> obtenerOcupaciones(
            @RequestParam(required = false) String q) {
        List<CatOcupacion> ocupaciones = catOcupacionRepository.findAllByOrderByIdAsc();
        List<Map<String, Object>> result = new ArrayList<>();
        Integer otraId = -1;
        for (CatOcupacion o : ocupaciones) {
            if ("Otra".equalsIgnoreCase(o.getNombre()) || "Otro".equalsIgnoreCase(o.getNombre())) {
                otraId = o.getId();
                continue;
            }
            if (matchesQuery(o.getNombre(), q)) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", o.getId());
                item.put("nombre", o.getNombre());
                result.add(item);
            }
        }
        Map<String, Object> otra = new LinkedHashMap<>();
        otra.put("id", otraId);
        otra.put("nombre", "Otra");
        result.add(otra);
        return ResponseEntity.ok(GenericResponse.exito("Catálogo de ocupaciones obtenido exitosamente", result));
    }

    @GetMapping("/estados")
    public ResponseEntity<GenericResponse<List<Map<String, Object>>>> obtenerEstados(
            @RequestParam(required = false) Integer paisId,
            @RequestParam(required = false) String pais,
            @RequestParam(required = false) String q) {
        List<Map<String, Object>> result = geoCatalogService.obtenerEstados(paisId, pais, q);
        return ResponseEntity.ok(GenericResponse.exito("Catálogo de estados obtenido exitosamente", result));
    }

    @GetMapping("/municipios")
    public ResponseEntity<GenericResponse<List<Map<String, Object>>>> obtenerMunicipios(
            @RequestParam(required = false) Integer estadoId,
            @RequestParam(required = false) String pais,
            @RequestParam(required = false) String estado,
            @RequestParam(required = false) String q) {
        List<Map<String, Object>> result = geoCatalogService.obtenerMunicipios(estadoId, pais, estado, q);
        return ResponseEntity.ok(GenericResponse.exito("Catálogo de municipios/ciudades obtenido exitosamente", result));
    }

    @GetMapping("/colonias")
    public ResponseEntity<GenericResponse<List<Map<String, Object>>>> obtenerColonias(
            @RequestParam(required = false) String codigoPostal,
            @RequestParam(required = false, defaultValue = "mx") String paisIso2,
            @RequestParam(required = false) Integer municipioId,
            @RequestParam(required = false) String q) {
        List<Map<String, Object>> result = geoCatalogService.obtenerColoniasPorCodigoPostal(codigoPostal, paisIso2, q);
        return ResponseEntity.ok(GenericResponse.exito("Catálogo de colonias obtenido exitosamente", result));
    }
}
