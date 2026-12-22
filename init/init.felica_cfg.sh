#!/vendor/bin/sh
#
# 依 oem 分割區 cust.prop 的 ro.somc.customerid 設定 vendor.felica.variant；讀不到或不認得就不設定。
# oem 分割區挪作他用的機型（例如 maple）讀不到 cust.prop，改依型號查 ro.vendor.felica.variant.<型號>。

CUST_PROP=/mnt/vendor/oem_cust/system-properties/cust.prop

if [ ! -r "$CUST_PROP" ]; then
    model=$(getprop ro.product.model)
    variant=$(getprop "ro.vendor.felica.variant.$model")
    [ -n "$variant" ] && setprop vendor.felica.variant "$variant"
    exit 0
fi

customerid=""
while IFS='=' read -r key value; do
    if [ "$key" = "ro.somc.customerid" ]; then
        # 只取開頭的數字，避免行尾殘留字元（例如 CR）
        customerid="${value%%[!0-9]*}"
        break
    fi
done < "$CUST_PROP"

case "$customerid" in
    608)  variant=docomo;;
    8981) variant=softbank;;
    6565) variant=kddi;;
    *)    exit 0;;
esac

setprop vendor.felica.variant "$variant"
