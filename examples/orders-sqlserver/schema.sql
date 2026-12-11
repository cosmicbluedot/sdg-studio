-- Realistic SQL Server DDL export (multi-schema [ref]/[dbo], IDENTITY, PERSISTED computed column, CHECK)

CREATE TABLE [ref].[Currency] (
    [CurrencyCode] CHAR(3)      NOT NULL,
    [CurrencyName] NVARCHAR(50) NOT NULL,
    CONSTRAINT [PK_Currency] PRIMARY KEY CLUSTERED ([CurrencyCode])
);
GO

CREATE TABLE [dbo].[Customer] (
    [CustomerId]   INT           IDENTITY(1,1) NOT NULL,
    [CustomerCode] VARCHAR(9)    NOT NULL,
    [FullName]     NVARCHAR(100) NOT NULL,
    [Email]        NVARCHAR(120) NULL,
    [Status]       VARCHAR(10)   NOT NULL CONSTRAINT [DF_Customer_Status] DEFAULT ('ACTIVE'),
    [CreatedAt]    DATETIME2(3)  NOT NULL,
    CONSTRAINT [PK_Customer] PRIMARY KEY CLUSTERED ([CustomerId]),
    CONSTRAINT [UQ_Customer_Code] UNIQUE ([CustomerCode]),
    CONSTRAINT [CK_Customer_Status] CHECK ([Status] IN ('ACTIVE', 'INACTIVE', 'SUSPENDED'))
);
GO

CREATE TABLE [dbo].[SalesOrder] (
    [OrderId]      BIGINT         IDENTITY(1000,1) NOT NULL,
    [CustomerId]   INT            NOT NULL,
    [CurrencyCode] CHAR(3)        NOT NULL,
    [Quantity]     INT            NOT NULL,
    [UnitPrice]    DECIMAL(10, 2) NOT NULL,
    [LineTotal]    AS ([Quantity] * [UnitPrice]) PERSISTED,
    [OrderDate]    DATE           NOT NULL,
    [ShipDate]     DATE           NULL,
    CONSTRAINT [PK_SalesOrder] PRIMARY KEY CLUSTERED ([OrderId]),
    CONSTRAINT [FK_SalesOrder_Customer] FOREIGN KEY ([CustomerId]) REFERENCES [dbo].[Customer] ([CustomerId]),
    CONSTRAINT [FK_SalesOrder_Currency] FOREIGN KEY ([CurrencyCode]) REFERENCES [ref].[Currency] ([CurrencyCode])
);
GO
