package com.proyecto.servicios.model.request.auth;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
public class PasswordChangeDTO {

    @NotBlank(message = "La contraseña actual es obligatoria")
    private String passwordActual;

    @NotBlank(message = "La nueva contraseña es obligatoria")
    @Size(min = 8, max = 12, message = "La nueva contraseña debe tener entre 8 y 12 caracteres")
    private String passwordNueva;

    @NotBlank(message = "La confirmacion de contraseña es obligatoria")
    private String passwordConfirmacion;
}
