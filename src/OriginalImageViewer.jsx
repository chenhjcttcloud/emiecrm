import React, {useLayoutEffect, useRef, useState} from 'react';
import {createPortal} from 'react-dom';
import './OriginalImageViewer.css';

// A new Feishu webview may not share the blob URL with the page that created it.
export default function OriginalImageViewer({url, name, onClose}) {
  const dialog = useRef(null), image = useRef(null);
  const [zoom, setZoom] = useState(null);
  useLayoutEffect(() => {
    const element = dialog.current;
    element.showModal();
    return () => element.close();
  }, []);
  useLayoutEffect(() => {
    if (!zoom) return;
    const img = image.current, pane = img.parentElement;
    pane.scrollLeft = img.clientWidth * zoom.x - pane.clientWidth / 2;
    pane.scrollTop = img.clientHeight * zoom.y - pane.clientHeight / 2;
  }, [zoom]);
  function toggleZoom(event) {
    if (zoom) return setZoom(null);
    const img = image.current, rect = img.getBoundingClientRect();
    if (!rect.width || !rect.height) return;
    setZoom({
      width: Math.max(img.naturalWidth, rect.width * 2),
      x: event.target === img ? (event.clientX - rect.left) / rect.width : 0.5,
      y: event.target === img ? (event.clientY - rect.top) / rect.height : 0.5
    });
  }
  function dismissBackground(event) {
    if (event.target === event.currentTarget) onClose();
  }
  return createPortal(<dialog ref={dialog} className="original-image-viewer" aria-label="原图预览"
    onCancel={onClose} onKeyDown={event => event.stopPropagation()} onClick={dismissBackground}>
    <div className="original-image-toolbar">
      <span title={name}>{name}</span>
      <button type="button" onClick={toggleZoom}>{zoom ? '适应窗口' : '放大'}</button>
      <a href={url} download={name}>下载原图</a>
      <button type="button" onClick={onClose}>关闭</button>
    </div>
    <div className="original-image-pane" onClick={dismissBackground}>
      <img ref={image} src={url} alt={name} onClick={toggleZoom} draggable={false}
        className={zoom ? 'is-zoomed' : ''} style={zoom ? {width:zoom.width} : undefined}/>
    </div>
  </dialog>, document.body);
}
