package mx.itch.opticaapp.util;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

import mx.itch.opticaapp.model.ItemVenta;

/** Los precios del catálogo son la base antes de IVA. */
public final class TotalesVenta {

    public static final int TASA_IVA = 16;
    public final double subtotal;
    public final double iva;
    public final double total;

    private TotalesVenta(BigDecimal base) {
        BigDecimal impuesto = base.multiply(BigDecimal.valueOf(TASA_IVA, 2))
                .setScale(2, RoundingMode.HALF_UP);
        subtotal = base.doubleValue();
        iva = impuesto.doubleValue();
        total = base.add(impuesto).doubleValue();
    }

    public static TotalesVenta calcular(List<ItemVenta> items) {
        BigDecimal base = BigDecimal.ZERO;
        for (ItemVenta item : items) {
            BigDecimal importe = BigDecimal.valueOf(item.precio)
                    .multiply(BigDecimal.valueOf(item.cantidad))
                    .setScale(2, RoundingMode.HALF_UP);
            base = base.add(importe);
        }
        return new TotalesVenta(base);
    }

    public static String etiquetaIva(int tasa) {
        return "IVA (" + tasa + " %)";
    }
}

