"use client";
import {apiFetch, errorMessage, ownerApi, type Send} from "@/lib/api";

import {useState} from "react";
import Link from "next/link";
import {FileText, Globe, RefreshCw, Store} from "lucide-react";
import {Alert} from "@/components/ui/alert";
import {Badge} from "@/components/ui/badge";
import {Button} from "@/components/ui/button";
import {Card} from "@/components/ui/card";
import {EmptyState} from "@/components/ui/empty-state";
import {Input, NativeSelect} from "@/components/ui/input";
import {Field} from "@/components/ui/label";
import {Skeleton} from "@/components/ui/skeleton";
import {Pagination} from "@/components/console/Pagination";
import {cn} from "@/lib/utils";
import {useApiData} from "@/lib/useApiData";

type Submission = {
  attemptedAt:string; cdrCode:string|null; description:string|null; notes:string[];
  errorCode:string|null; errorMessage:string|null; httpStatus:number|null;
};
type Receipt = {
  id:string; channel:"POS"|"WEB"; origin:string; created:string; issueDate:string; kind:"BOLETA"|"FACTURA"; total:number;
  customer:string|null; customerDocument:string|null; status:Status; series:string|null; number:number|null;
  hasXml:boolean; hasCdr:boolean; pdfUrl:string|null; environment:string|null; lastError:string|null; submission:Submission|null;
};
type Status = "PENDING"|"SUBMITTED"|"ACCEPTED"|"REJECTED";
type Page = {documents:Receipt[]; more:boolean};

export const receiptStatus:Record<Status,string> = {
  PENDING:"Pendiente de emisión", SUBMITTED:"Enviado, falta confirmar", ACCEPTED:"Aceptado por SUNAT", REJECTED:"Rechazado por SUNAT",
};
const tones = {PENDING:"warning", SUBMITTED:"default", ACCEPTED:"success", REJECTED:"destructive"} as const;
const channels = {POS:{label:"Tienda física", icon:Store}, WEB:{label:"Tienda virtual", icon:Globe}};
const money = new Intl.NumberFormat("es-PE",{style:"currency",currency:"PEN"});
const date = new Intl.DateTimeFormat("es-PE",{timeZone:"America/Lima",dateStyle:"short",timeStyle:"short"});
const channelTabs:[string,string][] = [["","Todos"],["POS","Tienda física"],["WEB","Tienda virtual"]];

export function receiptNumber(series:string|null, number:number|null) {
  return series && number!==null ? series+"-"+String(number).padStart(8,"0") : null;
}

/** Bandeja unificada de boletas y facturas de la tienda física y la virtual. */
export default function Receipts({store,send}:{store:string; send:Send}) {
  const path = "stores/"+store+"/billing/documents";
  const [channel,setChannel] = useState("");
  const [status,setStatus] = useState("");
  const [kind,setKind] = useState("");
  const [from,setFrom] = useState("");
  const [to,setTo] = useState("");
  const [page,setPage] = useState(0);
  const [refresh,setRefresh] = useState(0);
  const [message,setMessage] = useState("");
  const [busy,setBusy] = useState(false);

  const params = new URLSearchParams({page:String(page)});
  for (const [key,value] of [["channel",channel],["status",status],["kind",kind],["from",from],["to",to]]) if (value) params.set(key,value);
  const list = useApiData<Page>(ownerApi.url(path+"?"+params), refresh);
  const data = list.data;
  const reload = () => setRefresh(value=>value+1);
  const filter = (apply:()=>void) => {apply(); setPage(0);};

  async function act(id:string, action:"number"|"send"|"reconcile") {
    setBusy(true);
    setMessage(action==="reconcile" ? "Consultando el estado en Nubefact…" : "");
    try {
      const res = await send(path+"/"+id+"/"+action,"{}");
      if (!res.ok) throw new Error(await errorMessage(res, action==="number" ? "No se pudo asignar el número. Actualiza la lista y reintenta."
        : action==="send" ? "No se pudo confirmar el envío. Consulta el estado del comprobante." : "No se pudo consultar el estado. Puedes volver a consultarlo."));
      const result = await res.json();
      if (action==="number") setMessage("Número asignado: "+receiptNumber(result.series,result.number)+".");
      else setMessage(result.status==="SUBMITTED" ? "SUNAT aún no confirma el resultado. Vuelve a consultar en unos minutos."
        : receiptStatus[result.status as Status] ?? result.status);
    } catch (err) {
      setMessage(err instanceof Error ? err.message : "Revisa la conexión y vuelve a intentarlo.");
    } finally {setBusy(false); reload();}
  }

  async function download(id:string, file:"xml"|"cdr") {
    setBusy(true); setMessage("");
    try {
      const res = await apiFetch(ownerApi.url(path+"/"+id+"/files/"+file));
      if (res.status===404) throw new Error("El archivo ya no está disponible. Actualiza la lista.");
      if (!res.ok) throw new Error(await errorMessage(res,"No se pudo descargar el archivo."));
      const body:{filename:string; content:string} = await res.json();
      const bytes = Uint8Array.from(atob(body.content), char=>char.charCodeAt(0));
      const url = URL.createObjectURL(new Blob([bytes],{type:file==="xml"?"application/xml":"application/zip"}));
      const link = document.createElement("a");
      link.href = url;
      link.download = body.filename;
      document.body.appendChild(link);
      link.click();
      link.remove();
      window.setTimeout(()=>URL.revokeObjectURL(url),1000);
      setMessage("Descarga iniciada: "+body.filename);
    } catch (err) {
      setMessage(err instanceof Error ? err.message : "No se pudo descargar el archivo.");
    } finally {setBusy(false);}
  }

  return <div className="grid gap-4">
    <div className="flex flex-wrap items-center justify-between gap-3">
      <div role="tablist" aria-label="Canal de venta" className="flex flex-wrap gap-1 rounded-lg bg-muted p-1">
        {channelTabs.map(([k,v])=><button key={k} role="tab" aria-selected={channel===k} onClick={()=>filter(()=>setChannel(k))}
          className={cn("rounded-md px-3 py-1.5 text-sm font-medium transition-colors", channel===k ? "bg-card shadow-xs" : "text-muted-foreground hover:text-foreground")}>{v}</button>)}
      </div>
      <Button variant="outline" size="sm" onClick={reload}><RefreshCw/>Actualizar</Button>
    </div>
    <div className="grid gap-3 sm:grid-cols-2 lg:grid-cols-4">
      <Field label="Estado" htmlFor="receipt-status">
        <NativeSelect id="receipt-status" value={status} onChange={e=>filter(()=>setStatus(e.target.value))}>
          <option value="">Todos</option>
          {Object.entries(receiptStatus).map(([k,v])=><option key={k} value={k}>{v}</option>)}
        </NativeSelect></Field>
      <Field label="Tipo" htmlFor="receipt-kind">
        <NativeSelect id="receipt-kind" value={kind} onChange={e=>filter(()=>setKind(e.target.value))}>
          <option value="">Boletas y facturas</option><option value="BOLETA">Boletas</option><option value="FACTURA">Facturas</option>
        </NativeSelect></Field>
      <Field label="Desde" htmlFor="receipt-from"><Input id="receipt-from" type="date" value={from} onChange={e=>filter(()=>setFrom(e.target.value))}/></Field>
      <Field label="Hasta" htmlFor="receipt-to"><Input id="receipt-to" type="date" value={to} onChange={e=>filter(()=>setTo(e.target.value))}/></Field>
    </div>
    <p role="status" className="text-sm text-muted-foreground">{message}</p>
    {list.error!==null ? <Alert variant="destructive" title="No se pudieron cargar los comprobantes"><button className="underline" onClick={reload}>Reintentar</button></Alert>
      : !data ? <div className="grid gap-3">{Array.from({length:3},(_,i)=><Skeleton key={i} className="h-28"/>)}</div>
      : data.documents.length===0 ? <EmptyState icon={FileText} title="No hay comprobantes con estos filtros"
          description="Las boletas y facturas de tus ventas en tienda física y en la tienda virtual aparecerán aquí."/>
      : <ul className="grid gap-3">{data.documents.map(row=>{
        const Channel = channels[row.channel].icon;
        const number = receiptNumber(row.series,row.number);
        return <li key={row.id}><Card className="grid gap-3 p-4">
          <div className="flex flex-wrap items-start justify-between gap-3">
            <div className="grid gap-1">
              <p className="flex flex-wrap items-center gap-2">
                <strong>{row.kind==="FACTURA"?"Factura":"Boleta"}{number && " "+number}</strong>
                <Badge variant={tones[row.status] ?? "neutral"}>{receiptStatus[row.status] ?? row.status}</Badge>
                <Badge variant="outline"><Channel className="mr-1 size-3"/>{channels[row.channel].label}</Badge>
                {row.environment==="BETA" && <Badge variant="neutral">Pruebas</Badge>}
              </p>
              <p className="text-sm text-muted-foreground">{row.customer ? row.customer+(row.customerDocument ? " · "+row.customerDocument : "") : "Cliente varios"} · {date.format(new Date(row.created))}</p>
              <p className="font-mono text-xs text-muted-foreground">{row.channel==="POS" ? "Venta" : "Pedido"} #{row.origin.slice(0,8)}</p>
            </div>
            <p className="text-lg font-semibold tabular-nums">{money.format(row.total)}</p>
          </div>
          {row.lastError && row.status==="PENDING" && <Alert variant="warning">{row.lastError}</Alert>}
          <div className="flex flex-wrap items-center gap-2">
            {row.status==="PENDING" && row.number===null && <Button size="sm" disabled={busy} onClick={()=>act(row.id,"number")}>Asignar número</Button>}
            {row.status==="PENDING" && row.number!==null && <Button size="sm" disabled={busy} onClick={()=>act(row.id,"send")}>Enviar a Nubefact</Button>}
            {row.status==="SUBMITTED" && <Button size="sm" variant="outline" disabled={busy} onClick={()=>act(row.id,"reconcile")}>Consultar estado en Nubefact</Button>}
            {row.pdfUrl && <Button asChild size="sm" variant="outline"><a target="_blank" rel="noopener noreferrer" href={row.pdfUrl}>Ver PDF</a></Button>}
            {row.hasXml && <Button asChild size="sm" variant="ghost"><Link target="_blank" href={"/propietario/"+store+"/comprobantes/"+row.id}>Ver para imprimir</Link></Button>}
            {row.hasXml && <Button size="sm" variant="ghost" disabled={busy} onClick={()=>download(row.id,"xml")}>Descargar XML</Button>}
            {row.hasCdr && <Button size="sm" variant="ghost" disabled={busy} onClick={()=>download(row.id,"cdr")}>Descargar CDR (.zip)</Button>}
          </div>
          {row.submission && <details className="text-sm">
            <summary className="cursor-pointer text-primary">Detalle del envío</summary>
            <div className="mt-2 grid gap-1">
              <p>Intento registrado el {date.format(new Date(row.submission.attemptedAt))} (Lima).</p>
              {row.submission.cdrCode && <p>Código SUNAT: {row.submission.cdrCode}</p>}
              {row.submission.description && <p>{row.submission.description}</p>}
              {row.submission.notes.length>0 && <ul aria-label="Observaciones de SUNAT" className="list-disc pl-5">
                {row.submission.notes.map((note,index)=><li key={index}>{note}</li>)}</ul>}
              {row.submission.errorCode && <p>Código de error: {row.submission.errorCode}</p>}
              {row.submission.errorMessage && <p>{row.submission.errorMessage}</p>}
              {row.submission.httpStatus && <p>Nubefact respondió con HTTP {row.submission.httpStatus}.</p>}
              {row.status==="SUBMITTED" && <p>El resultado sigue pendiente. Se consulta solo cada cierto tiempo, o usa «Consultar estado en Nubefact».</p>}
            </div>
          </details>}
        </Card></li>;})}</ul>}
    {data && <Pagination page={page} hasNext={data.more} onPage={setPage}/>}
  </div>;
}
