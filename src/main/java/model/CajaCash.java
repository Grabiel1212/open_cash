package model;

public class CajaCash extends Empleado {

    private Integer id_caja_cash;
    private String pin;

    public CajaCash() {
        super();
    }

    public CajaCash(Integer id_caja_cash, String pin) {
        this.id_caja_cash = id_caja_cash;
        this.pin = pin;
    }

    public Integer getId_caja_cash() {
        return id_caja_cash;
    }

    public void setId_caja_cash(Integer id_caja_cash) {
        this.id_caja_cash = id_caja_cash;
    }

    public String getPin() {
        return pin;
    }

    public void setPin(String pin) {
        this.pin = pin;
    }
}