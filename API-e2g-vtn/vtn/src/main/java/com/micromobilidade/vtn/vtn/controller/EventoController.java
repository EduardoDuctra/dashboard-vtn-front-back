package com.micromobilidade.vtn.vtn.controller;

import com.micromobilidade.vtn.vtn.model.EventoFrontDTO;
import com.micromobilidade.vtn.vtn.service.EventoService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/vtn")
public class EventoController {

    private static final Logger log = LoggerFactory.getLogger(EventoController.class);

    private final EventoService service;


    public EventoController(EventoService service) {
        this.service = service;
    }


    @PostMapping("/create")
    public ResponseEntity<?> criarEvento(@RequestBody EventoFrontDTO dto) {

        log.info("POST /vtn/create recebido tipo={} inícioMs={} fimMs={}",
                dto.type(), dto.startTime(), dto.endTime());

        try {
            long dataInicial = dto.startTime();
            long dataFinal = dto.endTime();
            boolean conflito = service.verificarEvento(dataInicial, dataFinal);
            long agora = System.currentTimeMillis() - 10000;

            if (dataInicial < agora) {
                log.info("POST /vtn/create rejeitado status=400 motivo=data inválida");
                return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                        .body(Map.of("message", "Data invalida!"));
            }

            if (conflito) {
                log.info("POST /vtn/create rejeitado status=409 motivo=conflito de horários");
                return ResponseEntity.status(HttpStatus.CONFLICT)
                        .body(Map.of("message", "Evento já existente nesse intervalo de tempo"));
            }

            service.cadastrarEventoBanco(dto);
            log.info("POST /vtn/create concluído status=200 tipo={}", dto.type());
            return ResponseEntity.ok().build();
        } catch (RuntimeException e) {
            log.warn("POST /vtn/create interrompido tipo={} erro={}", dto.type(), e.getClass().getSimpleName());
            throw e;
        }
    }

    @GetMapping("/events")
    public ResponseEntity<?> listarEventos() {
        return ResponseEntity.ok(service.buscarEventos());

    }


    @GetMapping("/events-complete")
    public ResponseEntity<?> buscarEventosBanco() {
        return ResponseEntity.ok(service.buscarEventosBanco());
    }





    @DeleteMapping("/events/{apiId}")
    public ResponseEntity<?> deletarEvento(@PathVariable String apiId){


        service.deletarEvento(apiId);
        return ResponseEntity.ok().build();
    }
}
