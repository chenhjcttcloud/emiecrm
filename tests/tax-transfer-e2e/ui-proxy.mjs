import http from 'node:http';

// Fixed target only: expose the isolated test app to a loopback browser without
// giving either CRM access to a network with external routing.
http.createServer((request,response)=>{
  const upstream=http.request({hostname:'domestic-crm',port:5174,path:request.url,method:request.method,headers:request.headers},reply=>{
    response.writeHead(reply.statusCode,reply.headers);reply.pipe(response);
  });
  upstream.on('error',()=>{if(!response.headersSent)response.writeHead(502);response.end('Test application unavailable');});
  request.on('error',()=>upstream.destroy());request.pipe(upstream);
}).listen(5174,'0.0.0.0');
