"use client";

import {PageHeader} from "@/components/console/ConsoleShell";
import {useStore} from "../_panel/StoreContext";
import Receipts from "../Receipts";

export default function ReceiptsPage() {
  const {store, send} = useStore();
  return <>
    <PageHeader title="Comprobantes" description="Boletas y facturas de tus ventas en tienda física y en la tienda virtual, en un solo lugar."/>
    <Receipts store={store} send={send}/>
  </>;
}
