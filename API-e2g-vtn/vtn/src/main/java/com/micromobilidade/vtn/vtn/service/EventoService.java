package com.micromobilidade.vtn.vtn.service;

import com.micromobilidade.vtn.vtn.entity.EventoEnergy2GoEntity;
import com.micromobilidade.vtn.vtn.entity.EventoEntity;
import com.micromobilidade.vtn.vtn.entity.EventoUFSMEntity;
import com.micromobilidade.vtn.vtn.entity.InversorEntity;
import com.micromobilidade.vtn.vtn.model.*;
import com.micromobilidade.vtn.vtn.repository.EventoE2GRepository;
import com.micromobilidade.vtn.vtn.repository.EventoRepository;
import com.micromobilidade.vtn.vtn.repository.EventoUFSMRepository;
import com.micromobilidade.vtn.vtn.repository.InversorRepository;
import jakarta.annotation.PostConstruct;
import jakarta.transaction.Transactional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Collectors;

@Service
public class EventoService {

    private static final Logger log = LoggerFactory.getLogger(EventoService.class);

    private final RestClient restClient;
    private final String urlUFSM;
    private final String urlEnergy2Go;

    private final EventoRepository eventoRepository;
    private final InversorRepository inversorRepository;
    private final EventoUFSMRepository eventoUFSMRepository;
    private final EventoE2GRepository eventoE2GRepository;


    int idInversorUfsm = 1;
    int idInversorE2G = 2;


    public EventoService(
            @Value("${username}") String username,
            @Value("${password}") String password,
            @Value("${url}") String urlUFSM,
            @Value("${urlEnergy2Go}") String urlEnergy2Go,
            EventoRepository eventoRepository,
            InversorRepository inversorRepository, EventoUFSMRepository eventoUFSMRepository, EventoE2GRepository eventoE2GRepository
    ) {


        this.urlUFSM = urlUFSM;
        this.urlEnergy2Go = urlEnergy2Go;
        this.eventoRepository = eventoRepository;
        this.inversorRepository = inversorRepository;
        this.eventoUFSMRepository = eventoUFSMRepository;
        this.eventoE2GRepository = eventoE2GRepository;

        this.restClient = RestClient.builder()
                .defaultHeaders(headers ->
                        headers.setBasicAuth(username, password)
                )
                .build();
    }


    @PostConstruct
    public void carregarEventosAPI() {
        importarEventoApiUfsm();

        List<EventoEntity> eventos = eventoRepository.findByDataInicialAfter(LocalDateTime.now());


        //preciso buscar do banco e converter num DTO e mando para -> agendarEventoEnergy
        for(EventoEntity evento : eventos) {

            EventoFrontDTO dto = new EventoFrontDTO(
                    evento.getId().toString(),
                    evento.getPotenciaSolicitadaKw(),
                    evento.getTipoEventoUFSM(),
                    evento.getDataInicial()
                            .atZone(ZoneId.systemDefault())
                            .toInstant()
                            .toEpochMilli(),
                    evento.getDataFinal()
                            .atZone(ZoneId.systemDefault())
                            .toInstant()
                            .toEpochMilli()
            );

            agendarEventoEnergy(evento, dto);
        }
    }


    public void cadastrarEventoBanco (EventoFrontDTO eventoFrontDTO) {

        try {
            publicarDTOApiUFSM(eventoFrontDTO);
            log.info("UFSM aceitou o comando tipo={} inícioMs={}", eventoFrontDTO.type(), eventoFrontDTO.startTime());
        } catch (RuntimeException e) {
            log.warn("Envio do comando à UFSM sem confirmação tipo={} inícioMs={} erro={}",
                    eventoFrontDTO.type(), eventoFrontDTO.startTime(), e.getClass().getSimpleName());
            throw e;
        }

        EventoEntity evento;

        try {

            //salvar em evento
            evento = salvarEventoBanco(eventoFrontDTO);
        } catch (Exception e) {
            log.warn("Falha ao salvar evento no banco após aceite da UFSM tipo={} inícioMs={} erro={}",
                    eventoFrontDTO.type(), eventoFrontDTO.startTime(), e.getClass().getSimpleName());
            throw new RuntimeException(e);
        }

        agendarEventoEnergy(evento, eventoFrontDTO);
        try {
            Thread.sleep(5000);

            // Busca o ID da UFSM para salvar o vínculo local.
            EventoFrontDTO retornoComID = buscarEventoApi(eventoFrontDTO);
            salvarEventoApiBanco(evento, retornoComID);
        } catch (Exception e) {
            log.warn("Falha ao consultar evento na UFSM ou salvar vínculos no banco tipo={} inícioMs={} erro={}",
                    eventoFrontDTO.type(), eventoFrontDTO.startTime(), e.getClass().getSimpleName());
            throw new RuntimeException(e);
        }


    }



    @Transactional
    public EventoEntity salvarEventoBanco(EventoFrontDTO dto) {

        LocalDateTime dataInicial = Instant.ofEpochMilli(dto.startTime())
                .atZone(ZoneId.systemDefault())
                .toLocalDateTime()
                .truncatedTo(ChronoUnit.MINUTES);

        LocalDateTime dataFinal = Instant.ofEpochMilli(dto.endTime())
                .atZone(ZoneId.systemDefault())
                .toLocalDateTime()
                .truncatedTo(ChronoUnit.MINUTES);

        EventoEntity novoEvento = new EventoEntity();

        String chave = dto.type() + "_" + dataInicial + "_" + dataFinal;

        Optional<EventoEntity> existente = eventoRepository.findByChave(chave);

        if (existente.isPresent()) {
            return existente.get();
        }

        novoEvento.setDataInicial(dataInicial);
        novoEvento.setDataFinal(dataFinal);
        novoEvento.setPotenciaSolicitadaKw(dto.value());
        novoEvento.setTipoEventoUFSM(dto.type());
        novoEvento.setChave(chave);
        novoEvento.setStatus(StatusEvento.ATIVO);

        try {
            return eventoRepository.save(novoEvento);
        } catch (Exception e) {
            System.out.println("Erro ao salvar do Evento no banco");
            return eventoRepository.findByChave(chave).orElseThrow();
        }
    }



    @Transactional
    public void salvarEventoApiBanco(EventoEntity evento, EventoFrontDTO dto) {

        LocalDateTime dataInicial = Instant.ofEpochMilli(dto.startTime())
                .atZone(ZoneId.systemDefault())
                .toLocalDateTime()
                .truncatedTo(ChronoUnit.MINUTES);

        LocalDateTime dataFinal = Instant.ofEpochMilli(dto.endTime())
                .atZone(ZoneId.systemDefault())
                .toLocalDateTime()
                .truncatedTo(ChronoUnit.MINUTES);


        InversorEntity inversor = inversorRepository.findById(idInversorUfsm)
                .orElseThrow(() -> new RuntimeException("Evento interno não encontrado"));

        double valorPotenciaW = potenciaEmWattsDoEventoUfsm(dto);

        EventoUFSMEntity eventoUFSMEntity = new EventoUFSMEntity();
        eventoUFSMEntity.setEvento(evento);
        eventoUFSMEntity.setDataInicial(dataInicial);
        eventoUFSMEntity.setDataFinal(dataFinal);
        eventoUFSMEntity.setIdApi(dto.id());
        eventoUFSMEntity.setInversor(inversor);
        eventoUFSMEntity.setPotencia(valorPotenciaW);
        eventoUFSMEntity.setStatus(StatusEvento.ATIVO);


        try {
            eventoUFSMRepository.save(eventoUFSMEntity);
        } catch (Exception e) {
            System.out.println("Erro ao salvar na tabela EventoUFSM");
            throw new RuntimeException(e);
        }
    }

    @Transactional
    public void salvarEventoEnergy2Go(EventoEntity evento, EventoFrontDTO eventoFrontDTO) {

        System.out.println("SALVANDO ENERGY: evento " + evento.getId());

        LocalDateTime dataInicial = Instant.ofEpochMilli(eventoFrontDTO.startTime())
                .atZone(ZoneId.systemDefault())
                .toLocalDateTime()
                .truncatedTo(ChronoUnit.MINUTES);

        LocalDateTime dataFinal = Instant.ofEpochMilli(eventoFrontDTO.endTime())
                .atZone(ZoneId.systemDefault())
                .toLocalDateTime()
                .truncatedTo(ChronoUnit.MINUTES);

        InversorEntity inversor = inversorRepository.findById(idInversorE2G)
                .orElseThrow(() -> new RuntimeException("Evento interno não encontrado"));


        double valorPotenciaW = calculoInversor(inversor.getId(), eventoFrontDTO.value(), eventoFrontDTO.type());

        EventoEnergy2GoEntity eventoE2G = eventoE2GRepository.findByEvento(evento);

        if (eventoE2G == null) {
            System.out.println("Criando novo registro Energy");
            eventoE2G = new EventoEnergy2GoEntity();
        } else {
            System.out.println("Atualizando registro existente Energy");
        }

        eventoE2G.setEvento(evento);
        eventoE2G.setDataInicial(dataInicial);
        eventoE2G.setDataFinal(dataFinal);
        eventoE2G.setPotencia(valorPotenciaW);
        eventoE2G.setInversor(inversor);
        eventoE2G.setStatus(StatusEvento.ATIVO);

        try {
            eventoE2GRepository.save(eventoE2G);
        } catch (Exception e) {
            System.out.println("Erro ao salvar na tabela EventoEnergy2Go");
            throw new RuntimeException(e);
        }


    }


    //nao mexer
    //dividir potencia pela quantidade de inversores
    public Double calculoInversor(Integer idInversor, Double valor, TipoEvento tipoEventoUFSM) {

        InversorEntity inversor = inversorRepository.findById(idInversor)
                .orElseThrow(() -> new RuntimeException("Inversor não encontrado"));


        Double valorMaximoDescarga =
                inversor.getPotenciaMaximaDescargaPorBateriaW() * inversor.getQuantidadeBaterias();


        Double valorCalculado = valor / inversorRepository.count();

        if (valorCalculado > inversor.getPotenciaMaximaW() && tipoEventoUFSM == tipoEventoUFSM.limit_charge) {
            valorCalculado = inversor.getPotenciaMaximaW();
        }
        else if (valorCalculado > valorMaximoDescarga && tipoEventoUFSM == tipoEventoUFSM.inject) {
            valorCalculado = valorMaximoDescarga;
        }

        return valorCalculado;
    }



    public String publicarDTOApiUFSM(EventoFrontDTO eventoFrontDTO) {
        String startIso = Instant.ofEpochMilli(eventoFrontDTO.startTime()).toString();
        String endIso = Instant.ofEpochMilli(eventoFrontDTO.endTime()).toString();
        EventoAgendadoDTO comando = new EventoAgendadoDTO(
                eventoFrontDTO.type(), valorParaApiUfsm(eventoFrontDTO), startIso, endIso);
        log.info("Comando UFSM tipo={} início={} solicitadoW={} valorEnviado={} unidade={}",
                comando.type(), startIso, eventoFrontDTO.value(), comando.value(),
                comando.type() == TipoEvento.limit_charge ? "W" : "%");
        return enviarComando("UFSM", urlUFSM, "/events/create", comando);
    }

    private double valorParaApiUfsm(EventoFrontDTO dto) {
        return dto.type() == TipoEvento.limit_charge
                ? calculoInversor(idInversorUfsm, dto.value(), dto.type())
                : calculoPotenciaParaPorcentagem(dto, idInversorUfsm);
    }

    private double potenciaEmWattsDoEventoUfsm(EventoFrontDTO dto) {
        return dto.type() == TipoEvento.limit_charge
                ? dto.value()
                : calcularPorcentagemPotencia(dto.value(), idInversorUfsm, dto.type());
    }

    public String publicarDTOApiEnergy2Go(EventoFrontDTO eventoFrontDTO) {
        Double valorPorcentagem = calculoPotenciaParaPorcentagem(eventoFrontDTO, idInversorE2G);
        log.info("Comando Energy2Go tipo={} início={} solicitadoW={} levelEnviadoPct={}",
                eventoFrontDTO.type(), Instant.ofEpochMilli(eventoFrontDTO.startTime()),
                eventoFrontDTO.value(), valorPorcentagem);
        return enviarComando("Energy2Go", urlEnergy2Go, "/" + eventoFrontDTO.type(),
                new EventoDTOE2G(valorPorcentagem));
    }

    private String enviarComando(String destino, String urlBase, String caminho, Object comando) {
        String resposta = registrarChamadaExterna(destino, "POST", caminho, () -> restClient.post()
                .uri(urlBase + caminho)
                .body(comando)
                .retrieve()
                .toEntity(String.class));
        String resumo = resposta == null || resposta.isBlank() ? "(sem corpo)"
                : resposta.substring(0, Math.min(resposta.length(), 500)).replaceAll("\\p{Cntrl}", " ");
        log.info("Corpo da resposta do comando destino={} rota={} resposta={}", destino, caminho, resumo);
        return resposta;
    }

    private <T> T registrarChamadaExterna(String destino, String metodo, String caminho,
                                         Supplier<ResponseEntity<T>> chamada) {
        log.info("Requisição externa iniciada destino={} método={} rota={}", destino, metodo, caminho);
        try {
            ResponseEntity<T> resposta = chamada.get();
            log.info("Resposta externa destino={} método={} rota={} status={}",
                    destino, metodo, caminho, resposta.getStatusCode().value());
            return resposta.getBody();
        } catch (RestClientResponseException e) {
            log.warn("Erro HTTP externo destino={} método={} rota={} status={}",
                    destino, metodo, caminho, e.getStatusCode().value());
            throw e;
        } catch (RuntimeException e) {
            Throwable causa = e;
            while (causa.getCause() != null && causa.getCause() != causa) {
                causa = causa.getCause();
            }
            log.warn("Falha na chamada externa destino={} método={} rota={} erro={} causa={}",
                    destino, metodo, caminho, e.getClass().getSimpleName(), causa.getClass().getSimpleName());
            throw e;
        }
    }

    public EventoFrontDTO[] buscarEventos(){

        return registrarChamadaExterna("UFSM", "GET", "/events", () -> restClient.get()
                .uri(urlUFSM + "/events")
                .retrieve()
                .toEntity(EventoFrontDTO[].class));
    }


    //busco na API para pegar o ID com base na data e tipo evento (tabela chave)
    public EventoFrontDTO buscarEventoApi(EventoFrontDTO dto) {

        double valorConvertido = valorParaApiUfsm(dto);


        LocalDateTime dataInicialDto = Instant.ofEpochMilli(dto.startTime())
                .atZone(ZoneId.systemDefault())
                .toLocalDateTime()
                .truncatedTo(ChronoUnit.MINUTES);

        LocalDateTime dataFinalDto = Instant.ofEpochMilli(dto.endTime())
                .atZone(ZoneId.systemDefault())
                .toLocalDateTime()
                .truncatedTo(ChronoUnit.MINUTES);

        String chaveDto = dto.type() + "_" + dataInicialDto + "_" + dataFinalDto;

        EventoFrontDTO[] eventos = buscarEventos();

        for (EventoFrontDTO evento : eventos) {


            LocalDateTime dataInicialApi = Instant.ofEpochMilli(evento.startTime())
                    .atZone(ZoneId.systemDefault())
                    .toLocalDateTime()
                    .truncatedTo(ChronoUnit.MINUTES);

            LocalDateTime dataFinalApi = Instant.ofEpochMilli(evento.endTime())
                    .atZone(ZoneId.systemDefault())
                    .toLocalDateTime()
                    .truncatedTo(ChronoUnit.MINUTES);

            String chaveApi = evento.type() + "_" + dataInicialApi + "_" + dataFinalApi;

            boolean mesmaChave = chaveApi.equals(chaveDto);
            boolean mesmaPotencia = Math.abs(evento.value() - valorConvertido) < 1;

            if (mesmaChave && mesmaPotencia) {
                log.info("Evento registrado na UFSM id={} tipo={} inícioMs={} valorRegistrado={} unidade={}",
                        evento.id(), evento.type(), evento.startTime(), evento.value(),
                        evento.type() == TipoEvento.limit_charge ? "W" : "%");
                return evento;
            }
        }

        throw new RuntimeException("Evento não apareceu na API");
    }

    //nao mexer pq ta funcionado
    public void importarEventoApiUfsm(){

        EventoFrontDTO[] apiDTO = buscarEventos();

        for(EventoFrontDTO dto : apiDTO){

            LocalDateTime dataInicial = Instant.ofEpochMilli(dto.startTime())
                    .atZone(ZoneId.systemDefault())
                    .toLocalDateTime()
                    .truncatedTo(ChronoUnit.MINUTES);

            LocalDateTime dataFinal = Instant.ofEpochMilli(dto.endTime())
                    .atZone(ZoneId.systemDefault())
                    .toLocalDateTime()
                    .truncatedTo(ChronoUnit.MINUTES);

            double valor = potenciaEmWattsDoEventoUfsm(dto);

            EventoUFSMEntity eventoUfsm = eventoUFSMRepository
                    .findByIdApi(dto.id())
                    .orElse(new EventoUFSMEntity());

            eventoUfsm.setIdApi(dto.id());
            eventoUfsm.setDataInicial(dataInicial);
            eventoUfsm.setDataFinal(dataFinal);
            eventoUfsm.setPotencia(valor);
            eventoUfsm.setStatus(StatusEvento.ATIVO);


            InversorEntity inversor = inversorRepository.findById(idInversorUfsm).orElse(null);

            eventoUfsm.setInversor(inversor);


            String chave = dto.type() + "_" + dataInicial + "_" + dataFinal;

            Optional<EventoEntity> eventoOpt = eventoRepository.findByChave(chave);

            EventoEntity evento = eventoOpt.orElseGet(() -> {
                EventoEntity novo = new EventoEntity();
                novo.setDataInicial(dataInicial);
                novo.setDataFinal(dataFinal);
                novo.setChave(chave);
                novo.setPotenciaSolicitadaKw(valor);
                novo.setTipoEventoUFSM(dto.type());
                novo.setStatus(StatusEvento.ATIVO);
                return eventoRepository.save(novo);
            });

            eventoUfsm.setEvento(evento);

            try {
                eventoUFSMRepository.save(eventoUfsm);
            } catch (Exception e) {
                System.out.println("Erro ao salvar: " + e.getMessage());
                throw new RuntimeException(e);
            }


        }
    }

    public String deletarEventoAPIJean(String apiId){

        try {
            return restClient.delete()
                    .uri(urlUFSM + "/events/" + apiId)
                    .retrieve()
                    .body(String.class);
        } catch (Exception e) {
            System.out.println("Erro ao deletar: " + e.getMessage());
            e.printStackTrace();
            throw e;
        }
    }



    public String deletarEventoEnergy2Go() {
        return enviarComando("Energy2Go", urlEnergy2Go, "/" + TipoEvento.inject, new EventoDTOE2G(0.0));
    }


    public void deletarEvento(String apiId) {


        System.out.println("ID APi no deletar: " + apiId);

        EventoUFSMEntity ufsm = eventoUFSMRepository.findByIdApi(apiId)
                .orElseThrow(() -> new RuntimeException("Evento não encontrado"));

        EventoEntity evento = ufsm.getEvento();

        System.out.println("ID do evento: " + evento.getId());


        try {
            deletarEventoAPIJean(apiId);
            ufsm.setStatus(StatusEvento.INATIVO);

            eventoUFSMRepository.save(ufsm);

        } catch (Exception e) {
            System.out.println("Erro ao deletar no repositório da UFSM: " + e.getMessage());
        }


        EventoEnergy2GoEntity e2g = eventoE2GRepository.findByEvento(evento);

        LocalDateTime agora = LocalDateTime.now();
        System.out.println("Agora: " + agora);
        System.out.println("Hora inicial: " + ufsm.getDataInicial());

        if (e2g != null) {
            e2g.setStatus(StatusEvento.INATIVO);
        }

        boolean jaComecou = agora.isAfter(ufsm.getDataInicial());
        boolean aindaNaoTerminou = agora.isBefore(ufsm.getDataFinal());



        try {
            if (jaComecou && aindaNaoTerminou) {

                System.out.println("Evento em execução, cancelando na Energy");

                deletarEventoEnergy2Go();

                if (e2g != null) {
                    eventoE2GRepository.save(e2g);
                }

            } else {

                System.out.println("Evento NÃO está em execução, não precisa cancelar na Energy");

                if (e2g != null) {
                    eventoE2GRepository.save(e2g);
                }
            }

        } catch (Exception e) {
            System.out.println("Erro ao deletar no repositório da energy: " + e.getMessage());
        }

        evento.setStatus(StatusEvento.INATIVO);
        eventoRepository.save(evento);

    }


    public boolean verificarEvento(long dataInicial, long dataFinal){
        EventoFrontDTO[] eventos = registrarChamadaExterna("UFSM", "GET", "/events", () -> restClient.get()
                .uri(urlUFSM + "/events")
                .retrieve()
                .toEntity(EventoFrontDTO[].class));

        for(EventoFrontDTO evento : eventos){
            long dataInicialDTO = evento.startTime();
            long dataFinalDTO = evento.endTime();

            boolean conflito = (dataInicial < dataFinalDTO) && (dataInicialDTO < dataFinal);

            if (conflito){
                return true;
            }
        }

        return false;
    }


    //preciso pq o inversor da UFSM é por % e no input eu mando o valor em watts
    public Double calculoPotenciaParaPorcentagem(EventoFrontDTO dto, Integer idInversor) {


        InversorEntity inversor = inversorRepository.findById(idInversor)
                .orElseThrow(() -> new RuntimeException("Inversor não encontrado"));

        Double potenciaInversor = calculoInversor(inversor.getId(), dto.value(), dto.type());

        Double porcentagemPotencia =0.0;

        if(dto.type()==TipoEvento.inject){

            Double valorMaximoDescarga =
                    inversor.getPotenciaMaximaDescargaPorBateriaW() * inversor.getQuantidadeBaterias();

            porcentagemPotencia =
                    (potenciaInversor * 100) / valorMaximoDescarga;


        } else{
            porcentagemPotencia =
                    (potenciaInversor * 100) / inversor.getPotenciaMaximaW();

        }

        if (porcentagemPotencia > 100) {
            porcentagemPotencia = 100.0;
        }

        return porcentagemPotencia;
    }

    public Double calcularPorcentagemPotencia(Double porcentagem, Integer idInversor, TipoEvento tipo) {



        InversorEntity inversor = inversorRepository.findById(idInversor)
                .orElseThrow(() -> new RuntimeException("Inversor não encontrado"));

        Double potencia;

        if (tipo == TipoEvento.inject) {

            Double valorMaximoDescarga =
                    inversor.getPotenciaMaximaDescargaPorBateriaW() * inversor.getQuantidadeBaterias();

            potencia = (porcentagem * valorMaximoDescarga) / 100;


            if (potencia > valorMaximoDescarga) {
                potencia = valorMaximoDescarga;
            }

        } else {

            Double potenciaMaxima = inversor.getPotenciaMaximaW();

            potencia = (porcentagem * potenciaMaxima) / 100;


            if (potencia > potenciaMaxima) {
                potencia = potenciaMaxima;
            }
        }

        return potencia;
    }

    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(1);

    //preciso do EventoFrontDTO -> pq faz as conversões dps em publicarDTOApiEnergy2Go

    private String agendarEventoEnergy(EventoEntity evento, EventoFrontDTO dto){

        LocalDateTime inicio = Instant.ofEpochMilli(dto.startTime())
                .atZone(ZoneId.systemDefault()).toLocalDateTime();

        LocalDateTime fim = Instant.ofEpochMilli(dto.endTime())
                .atZone(ZoneId.systemDefault()).toLocalDateTime();

        long atrasoInicio = Duration.between(LocalDateTime.now(), inicio).toMillis();
        long atrasoFim = Duration.between(LocalDateTime.now(), fim).toMillis();

        if(atrasoInicio < 0){
            atrasoInicio = 0;
        }

        if(atrasoFim < 0){
            atrasoFim = 0;
        }


        log.info("Agendando Energy2Go tipo={} início={} fim={} atrasoInícioMs={} atrasoFimMs={}",
                dto.type(), Instant.ofEpochMilli(dto.startTime()), Instant.ofEpochMilli(dto.endTime()),
                atrasoInicio, atrasoFim);

        scheduler.schedule(() -> {
            try {
                log.info("Executando início Energy2Go tipo={}", dto.type());
                publicarDTOApiEnergy2Go(dto);
                log.info("Energy2Go aceitou o comando tipo={} inícioMs={}", dto.type(), dto.startTime());
            } catch (Exception e) {
                log.warn("Envio do comando à Energy2Go sem confirmação tipo={} inícioMs={} erro={}",
                        dto.type(), dto.startTime(), e.getClass().getSimpleName());
                return;
            }

            try {
                salvarEventoEnergy2Go(evento, dto);
            } catch (RuntimeException e) {
                log.warn("Falha ao salvar parcela aceita pela Energy2Go eventoId={} erro={}",
                        evento.getId(), e.getClass().getSimpleName());
            }
        }, atrasoInicio, TimeUnit.MILLISECONDS);


        scheduler.schedule(() -> {
            try {
                log.info("Executando encerramento Energy2Go tipo={}", dto.type());
                deletarEventoEnergy2Go();
            } catch (Exception e) {
                log.warn("Falha ao finalizar evento Energy2Go tipo={} erro={}", dto.type(), e.getClass().getSimpleName());
            }
        }, atrasoFim, TimeUnit.MILLISECONDS);

        return "Evento agendado com sucesso";
    }
//    public String agendarEventoEnergy(EventoFrontDTO dto){
//
//        LocalDateTime dataInicialConvertida = Instant.ofEpochMilli(dto.startTime())
//                .atZone(ZoneId.systemDefault()).toLocalDateTime();
//
//
//        LocalDateTime dataFinalConvertida = Instant.ofEpochMilli(dto.endTime())
//                .atZone(ZoneId.systemDefault()).toLocalDateTime();
//
//
//
//        long atraso = Duration.between(LocalDateTime.now(), dataInicialConvertida).toMillis();
//        long duracao = Duration.between(LocalDateTime.now(), dataFinalConvertida).toMillis();
//
//        if(atraso < 0){
//            atraso = 0;
//        }
//
//        scheduler.schedule(() -> {
//            try {
//                publicarDTOApiEnergy2Go(dto);
//            } catch (Exception e) {
//                System.out.println("Erro ao executar evento Energy2Go: " + e.getMessage());
//            }
//        }, atraso, TimeUnit.MILLISECONDS);
//
//        scheduler.schedule(() -> {
//
//            try {
//                log.info("Executando encerramento Energy2Go tipo={}", dto.type());
//                deletarEventoEnergy2Go();
//            } catch (Exception e) {
//                log.warn("Falha ao finalizar evento Energy2Go tipo={} erro={}", dto.type(), e.getClass().getSimpleName());
//            }
//        }, duracao, TimeUnit.MILLISECONDS);
//
//        return "Evento agendado com sucesso";
//    }


    public List<EventosUnificadosDTO> buscarEventosBanco(){


        List<EventoEntity> eventos = eventoRepository.findAll();

        List<EventosUnificadosDTO> dtos = new ArrayList<>();

        for (EventoEntity evento : eventos) {

            EventoUFSMEntity ufsm = eventoUFSMRepository.findByEvento(evento);
            boolean ufsmAtivo = ufsm != null && ufsm.getStatus() == StatusEvento.ATIVO;

            EventoEnergy2GoEntity e2g = eventoE2GRepository.findByEvento(evento);
            boolean energyAtivo = e2g != null && e2g.getStatus() == StatusEvento.ATIVO;


            if (!ufsmAtivo && !energyAtivo) {
                continue;
            }

            double potenciaUFSM = 0.0;
            double potenciaEnergy2Go = 0.0;
            String idAPI = null;

            if (ufsm != null) {

                idAPI = ufsm.getIdApi();

                if (ufsm.getStatus() == StatusEvento.ATIVO) {
                    potenciaUFSM = ufsm.getPotencia();
                }
            }

            if (energyAtivo) {
                potenciaEnergy2Go = e2g.getPotencia();
            }

            double total = potenciaUFSM + potenciaEnergy2Go;

            EventosUnificadosDTO unificado = new EventosUnificadosDTO(
                    evento.getId(),
                    total,
                    evento.getTipoEventoUFSM(),
                    evento.getDataInicial().atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),
                    evento.getDataFinal().atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),
                    idAPI,
                    evento.getStatus().toString()
            );

            dtos.add(unificado);
        }

        return dtos;
    }

    //sincronia a cada 15s -> pode apagar dados na api
    @Scheduled(fixedRate = 15000)
    public void sincronizar() {
        sincronizarAPI();
    }

    public void sincronizarAPI() {

        EventoFrontDTO[] eventosApi = buscarEventos();

        List<EventoUFSMEntity> eventosBanco = eventoUFSMRepository.findAll();

        Set<String> idsApi = Arrays.stream(eventosApi)
                .map(EventoFrontDTO::id)
                .collect(Collectors.toSet());

        LocalDateTime agora = LocalDateTime.now();

        for (EventoUFSMEntity banco : eventosBanco) {

            if (banco.getIdApi() == null) {
                continue;
            }

            boolean existeNaApi = idsApi.contains(banco.getIdApi());

            if (!existeNaApi && banco.getStatus() == StatusEvento.ATIVO) {

                System.out.println("Evento removido da API: " + banco.getIdApi());

                banco.setStatus(StatusEvento.INATIVO);
                eventoUFSMRepository.save(banco);
            }
        }
    }


}
