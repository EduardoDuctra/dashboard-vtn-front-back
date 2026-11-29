package com.micromobilidade.vtn.vtn.model;

public record EventoAgendadoDTO(TipoEvento type,
                                Double value,
                                String startTime,
                                String endTime) {
}
