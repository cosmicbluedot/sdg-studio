-- Data Source 2: SQL Server (Downstream Claims Microservice referencing DB2 z/OS members)
CREATE TABLE [dbo].[Claim] (
    [ClaimId]      BIGINT         IDENTITY(10000,1) NOT NULL,
    [TenantId]     CHAR(3)        NOT NULL,
    [MemberId]     CHAR(9)        NOT NULL,
    [ClaimNumber]  VARCHAR(14)    NOT NULL,
    [ClaimStatus]  VARCHAR(12)    NOT NULL,
    [FiledDate]    DATE           NOT NULL,
    [TotalAmount]  DECIMAL(12, 2) NOT NULL,
    CONSTRAINT [PK_Claim] PRIMARY KEY CLUSTERED ([ClaimId]),
    CONSTRAINT [UQ_ClaimNumber] UNIQUE ([ClaimNumber]),
    CONSTRAINT [CK_ClaimStatus] CHECK ([ClaimStatus] IN ('OPEN', 'APPROVED', 'PAID', 'DENIED'))
);
GO

CREATE TABLE [dbo].[ClaimNote] (
    [NoteId]       BIGINT        IDENTITY(1,1) NOT NULL,
    [ClaimId]      BIGINT        NOT NULL,
    [NoteText]     NVARCHAR(200) NOT NULL,
    CONSTRAINT [PK_ClaimNote] PRIMARY KEY CLUSTERED ([NoteId]),
    CONSTRAINT [FK_ClaimNote_Claim] FOREIGN KEY ([ClaimId]) REFERENCES [dbo].[Claim] ([ClaimId])
);
GO
